package br.yggdrasil.esp32;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.app.TimePickerDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Looper;
import android.text.InputType;
import android.util.Base64;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Yggdrasil Esp32 — editor estilo MacroDroid para ESP32-S3 via cabo OTG.
 * Funcional primeiro, seguranca depois (decisao do Rafael, 2026-12-19).
 *
 * Fluxo: conectar OTG -> montar regras (sensor de luz, relogio) ->
 * "Enviar firmware + regras" grava main.py/engine.py/config.json na placa
 * pelo REPL do MicroPython e reinicia. A placa executa sozinha depois.
 */
public class MainActivity extends Activity {
    private static final String ACAO_USB = "br.yggdrasil.esp32.USB_PERMISSAO";
    private static final int FUNDO = Color.rgb(18, 26, 18);
    private static final int CARTAO = Color.rgb(35, 48, 35);
    private static final int VERDE = Color.rgb(76, 175, 80);
    private static final int VERDE_ESCURO = Color.rgb(46, 125, 50);
    private static final int TEXTO = Color.rgb(232, 245, 233);
    private static final int TEXTO_FRACO = Color.rgb(165, 190, 168);

    private UsbManager usbManager;
    private UsbSerial serial;
    private TextView statusConexao;
    private TextView console;
    private ScrollView consoleScroll;
    private LinearLayout listaRegras;
    private EditText campoWifiSsid;
    private EditText campoWifiSenha;
    private CheckBox caixaWifiIncluir;
    private CheckBox caixaWifiLembrar;
    private EditText campoIpPlaca;
    private TextView statusPlacaWifi;
    private Button bTerminalWifi;
    private volatile boolean terminalWifiLigado = false;
    private volatile int ultimoLogWifi = 0;
    private volatile boolean silenciarConsole = false;
    private final List<RegraUi> regras = new ArrayList<>();
    private BroadcastReceiver usbReceiver;
    private boolean ocupado = false;
    private TextView statusMicroPython;
    private Spinner escolhaVarianteMp;
    private Spinner escolhaFlashMp;
    private volatile boolean operacaoPlaca = false;
    private final List<LinearLayout> corposSecoes = new ArrayList<>();
    private final List<TextView> setasSecoes = new ArrayList<>();
    // Editor de regras unico, compartilhado: mora dentro de OTG ou de Wi-Fi,
    // conforme a categoria aberta por ultimo (sem duplicar logica nem estado).
    private LinearLayout cartaoRegrasView;
    private LinearLayout slotRegrasOtg;
    private LinearLayout slotRegrasWifi;

    /** Wi-Fi capturado na tela; a senha nunca entra no config.json nem no log. */
    private static class WifiConfig {
        final String ssid;
        final String senha;
        WifiConfig(String ssid, String senha) { this.ssid = ssid; this.senha = senha; }
    }

    /** Uma regra na tela: campos guardados por nome. */
    private static class RegraUi {
        String tipo; // "luz" ou "relogio"
        LinearLayout cartao;
        TextView seta;
        final Map<String, EditText> campos = new HashMap<>();
        final Map<String, Spinner> escolhas = new HashMap<>();
        final Map<String, CheckBox> caixas = new HashMap<>();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        usbManager = (UsbManager) getSystemService(Context.USB_SERVICE);
        serial = new UsbSerial(usbManager, new UsbSerial.Listener() {
            @Override public void onDados(String texto) {
                // Durante a gravacao do segredos.py o REPL pode ecoar o script;
                // nada disso vai para o console (a senha nao aparece nem codificada).
                if (!silenciarConsole) runOnUiThread(() -> anexarConsole(texto));
            }
            @Override public void onErro(String mensagem) {
                runOnUiThread(() -> log("[app] " + mensagem));
            }
        });
        montarTela();
        registrarReceiverUsb();
        carregarSalvo();
        if (regras.isEmpty()) {
            adicionarRegraLuz(null);
            adicionarRegraRelogio(null);
        }
        log("[app] Yggdrasil Esp32 pronto. Ligue o ESP32-S3 no cabo OTG e toque em Conectar.");
        Intent intent = getIntent();
        if (intent != null && UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(intent.getAction())) {
            conectar();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (campoWifiSsid != null) salvarWifiPrefs();
    }

    @Override
    protected void onDestroy() {
        if (usbReceiver != null) {
            try { unregisterReceiver(usbReceiver); } catch (Exception ignored) { }
        }
        terminalWifiLigado = false;
        serial.fechar();
        super.onDestroy();
    }

    // ---------------- tela ----------------

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private GradientDrawable fundoArredondado(int cor, int raioDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(cor);
        g.setCornerRadius(dp(raioDp));
        return g;
    }

    private TextView texto(String s, int tamanho, int cor, boolean negrito) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(tamanho);
        t.setTextColor(cor);
        if (negrito) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private Button botao(String s, boolean principal) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setTextColor(principal ? Color.WHITE : TEXTO);
        b.setBackground(fundoArredondado(principal ? VERDE_ESCURO : Color.rgb(55, 72, 55), 14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(4), 0, dp(4));
        b.setLayoutParams(lp);
        return b;
    }

    private LinearLayout cartao(LinearLayout pai, String titulo) {
        return cartao(pai, titulo, true, null);
    }

    private LinearLayout cartao(LinearLayout pai, String titulo, boolean expandido) {
        return cartao(pai, titulo, expandido, null);
    }

    /** Cartao compacto e recolhivel: tocar no titulo recolhe/expande o corpo. */
    private LinearLayout cartao(LinearLayout pai, String titulo, boolean expandido,
                                final Runnable aoExpandir) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(fundoArredondado(CARTAO, 18));
        c.setPadding(dp(14), dp(10), dp(14), dp(10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(4), 0, dp(4));
        c.setLayoutParams(lp);
        LinearLayout corpo = new LinearLayout(this);
        corpo.setOrientation(LinearLayout.VERTICAL);
        if (titulo != null) {
            LinearLayout cabecalho = new LinearLayout(this);
            cabecalho.setOrientation(LinearLayout.HORIZONTAL);
            cabecalho.setGravity(Gravity.CENTER_VERTICAL);
            TextView t = texto(titulo, 18, TEXTO, true);
            t.setLayoutParams(new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            cabecalho.addView(t);
            TextView seta = texto(expandido ? "▾" : "▸", 20, TEXTO_FRACO, true);
            cabecalho.addView(seta);
            corpo.setVisibility(expandido ? View.VISIBLE : View.GONE);
            cabecalho.setOnClickListener(v -> {
                boolean abrir = corpo.getVisibility() != View.VISIBLE;
                corpo.setVisibility(abrir ? View.VISIBLE : View.GONE);
                seta.setText(abrir ? "▾" : "▸");
                if (abrir && aoExpandir != null) aoExpandir.run();
            });
            c.addView(cabecalho);
            corposSecoes.add(corpo);
            setasSecoes.add(seta);
        }
        c.addView(corpo);
        pai.addView(c);
        return corpo;
    }

    private EditText campo(LinearLayout pai, RegraUi r, String chave, String rotulo,
                           String valor, boolean numero) {
        pai.addView(texto(rotulo, 14, TEXTO_FRACO, false));
        EditText e = new EditText(this);
        e.setText(valor);
        e.setTextColor(TEXTO);
        e.setHintTextColor(TEXTO_FRACO);
        e.setBackground(fundoArredondado(Color.rgb(24, 34, 24), 10));
        e.setPadding(dp(12), dp(10), dp(12), dp(10));
        if (numero) e.setInputType(InputType.TYPE_CLASS_NUMBER);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(2), 0, dp(8));
        e.setLayoutParams(lp);
        pai.addView(e);
        if (r != null) r.campos.put(chave, e);
        return e;
    }

    private Spinner escolha(LinearLayout pai, RegraUi r, String chave, String rotulo,
                            String[] opcoes, int selecionado) {
        pai.addView(texto(rotulo, 14, TEXTO_FRACO, false));
        Spinner s = new Spinner(this);
        ArrayAdapter<String> ad = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, opcoes);
        s.setAdapter(ad);
        s.setSelection(selecionado);
        s.setBackground(fundoArredondado(Color.rgb(24, 34, 24), 10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(2), 0, dp(8));
        s.setLayoutParams(lp);
        pai.addView(s);
        if (r != null) r.escolhas.put(chave, s);
        return s;
    }

    private CheckBox caixa(LinearLayout pai, RegraUi r, String chave, String rotulo, boolean marcado) {
        CheckBox c = new CheckBox(this);
        c.setText(rotulo);
        c.setTextColor(TEXTO);
        c.setChecked(marcado);
        pai.addView(c);
        if (r != null) r.caixas.put(chave, c);
        return c;
    }

    private void montarTela() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(FUNDO);
        LinearLayout raiz = new LinearLayout(this);
        raiz.setOrientation(LinearLayout.VERTICAL);
        raiz.setPadding(dp(14), dp(14), dp(14), dp(24));
        scroll.addView(raiz);

        LinearLayout cabecalho = new LinearLayout(this);
        cabecalho.setOrientation(LinearLayout.HORIZONTAL);
        cabecalho.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout titulos = new LinearLayout(this);
        titulos.setOrientation(LinearLayout.VERTICAL);
        titulos.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        titulos.addView(texto("🌳 Yggdrasil Esp32", 26, TEXTO, true));
        titulos.addView(texto("Regras estilo MacroDroid para o ESP32-S3, por OTG ou Wi-Fi.",
                14, TEXTO_FRACO, false));
        cabecalho.addView(titulos);
        Button engrenagem = new Button(this);
        engrenagem.setText("⚙️");
        engrenagem.setTextSize(24);
        engrenagem.setAllCaps(false);
        engrenagem.setContentDescription("Configurações");
        engrenagem.setBackground(fundoArredondado(CARTAO, 14));
        LinearLayout.LayoutParams lpEngrenagem = new LinearLayout.LayoutParams(dp(56), dp(56));
        lpEngrenagem.setMargins(dp(8), 0, 0, 0);
        engrenagem.setLayoutParams(lpEngrenagem);
        engrenagem.setOnClickListener(v -> abrirConfiguracoes());
        cabecalho.addView(engrenagem);
        raiz.addView(cabecalho);

        LinearLayout linhaRecolher = new LinearLayout(this);
        linhaRecolher.setOrientation(LinearLayout.HORIZONTAL);
        Button bRecolherTudo = botao("▸ Recolher tudo", false);
        bRecolherTudo.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        bRecolherTudo.setOnClickListener(v -> definirTudoAberto(false));
        linhaRecolher.addView(bRecolherTudo);
        Button bExpandirTudo = botao("▾ Expandir tudo", false);
        LinearLayout.LayoutParams lpExpandir = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lpExpandir.setMargins(dp(8), 0, 0, 0);
        bExpandirTudo.setLayoutParams(lpExpandir);
        bExpandirTudo.setOnClickListener(v -> definirTudoAberto(true));
        linhaRecolher.addView(bExpandirTudo);
        raiz.addView(linhaRecolher);

        // Frente: apenas 3 categorias, sempre colapsadas ao abrir.
        LinearLayout cOtg = cartao(raiz, "🔌 OTG", false,
                () -> moverRegrasPara(slotRegrasOtg));
        LinearLayout cConexao = cartao(cOtg, "🔌 Conexão OTG", false);
        statusConexao = texto("Não conectado", 15, TEXTO_FRACO, false);
        cConexao.addView(statusConexao);
        Button bConectar = botao("Conectar no ESP32 (OTG)", true);
        bConectar.setOnClickListener(v -> conectar());
        cConexao.addView(bConectar);
        Button bDesconectar = botao("Desconectar", false);
        bDesconectar.setOnClickListener(v -> {
            serial.fechar();
            statusConexao.setText("Não conectado");
            log("[app] Desconectado.");
        });
        cConexao.addView(bDesconectar);
        Button bReiniciar = botao("Reiniciar placa", false);
        bReiniciar.setOnClickListener(v -> emSegundoPlano(() -> {
            exigirConexao();
            serial.escrever("\u0003\u0003import machine; machine.reset()\r\n");
            log("[app] Reinicio enviado.");
        }));
        cConexao.addView(bReiniciar);

        LinearLayout cMicroPython = cartao(cOtg, "🐍 MicroPython na placa", false);
        statusMicroPython = texto("MicroPython: não verificado ainda.", 15, TEXTO_FRACO, false);
        cMicroPython.addView(statusMicroPython);
        cMicroPython.addView(texto("Ao enviar as regras, o app detecta: com MicroPython, "
                + "envia só os arquivos Python; sem MicroPython, pede confirmação, "
                + "apaga a placa, grava o MicroPython oficial do ESP32-S3 pelo OTG "
                + "e depois envia as regras.", 13, TEXTO_FRACO, false));
        Button bDetectarMp = botao("🔎 Detectar placa e MicroPython", false);
        bDetectarMp.setOnClickListener(v -> detectarMicroPythonNaTela());
        cMicroPython.addView(bDetectarMp);
        escolhaVarianteMp = escolha(cMicroPython, null, null, "Variante do MicroPython",
                new String[]{"Padrão (sem PSRAM ou PSRAM quad)",
                        "Octal PSRAM (placas N8R8/N16R8)"}, 0);
        escolhaFlashMp = escolha(cMicroPython, null, null,
                "Flash se a detecção falhar (o app tenta detectar o tamanho)",
                new String[]{"8 MB", "4 MB", "16 MB", "32 MB"}, 0);
        Button bGravarMp = botao("⬇️ Gravar MicroPython (apaga a placa)", true);
        bGravarMp.setOnClickListener(v -> confirmarGravarMicroPython(false));
        cMicroPython.addView(bGravarMp);
        Button bResetFirmware = botao("🛠️ Resetar firmware corrompido", false);
        bResetFirmware.setOnClickListener(v -> confirmarGravarMicroPython(true));
        cMicroPython.addView(bResetFirmware);
        cMicroPython.addView(texto("Se a placa não entrar no modo de gravação sozinha, "
                + "segure o botão BOOT, ligue o cabo OTG, solte o BOOT e toque de novo.",
                13, TEXTO_FRACO, false));

        LinearLayout cWifi = cartao(cOtg, "📶 Wi-Fi da placa", false);
        cWifi.addView(texto("Mande a rede e a senha pelo cabo OTG. Elas vao direto "
                + "para o segredos.py na placa: nao entram no config.json, "
                + "no GitHub nem no console.", 13, TEXTO_FRACO, false));
        campoWifiSsid = campo(cWifi, null, null, "Nome da rede (SSID)", "", false);
        campoWifiSsid.setHint("Ex.: MinhaRede");
        campoWifiSsid.setSingleLine(true);
        campoWifiSenha = campo(cWifi, null, null, "Senha do Wi-Fi", "", false);
        campoWifiSenha.setHint("Senha da rede (vazio = rede aberta)");
        campoWifiSenha.setSingleLine(true);
        campoWifiSenha.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        Button bMostrarSenha = botao("👁️ Mostrar senha", false);
        bMostrarSenha.setOnClickListener(v -> {
            boolean oculta = (campoWifiSenha.getInputType()
                    & InputType.TYPE_TEXT_VARIATION_PASSWORD) != 0;
            campoWifiSenha.setInputType(InputType.TYPE_CLASS_TEXT | (oculta
                    ? InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                    : InputType.TYPE_TEXT_VARIATION_PASSWORD));
            campoWifiSenha.setSelection(campoWifiSenha.getText().length());
            bMostrarSenha.setText(oculta ? "🙈 Ocultar senha" : "👁️ Mostrar senha");
        });
        cWifi.addView(bMostrarSenha);
        caixaWifiIncluir = caixa(cWifi, null, null,
                "Enviar Wi-Fi junto com firmware/regras", true);
        caixaWifiLembrar = caixa(cWifi, null, null,
                "Lembrar senha neste celular", false);
        Button bEnviarWifi = botao("📶 Enviar só o Wi-Fi e reiniciar", true);
        bEnviarWifi.setOnClickListener(v -> enviarSoWifi());
        cWifi.addView(bEnviarWifi);
        Button bApagarWifi = botao("Apagar Wi-Fi da placa", false);
        bApagarWifi.setOnClickListener(v -> confirmarApagarWifi());
        cWifi.addView(bApagarWifi);
        carregarWifiSalvo();

        LinearLayout cCategoriaWifi = cartao(raiz, "📡 Wi-Fi", false,
                () -> moverRegrasPara(slotRegrasWifi));
        LinearLayout cPlacaWifi = cartao(cCategoriaWifi, "📡 Placa por Wi-Fi", false);
        cPlacaWifi.addView(texto("Com a placa na mesma rede Wi-Fi do celular: "
                + "veja o terminal e mande regras sem o cabo. Primeira vez, "
                + "mande o Wi-Fi pela categoria OTG e atualize o firmware.",
                13, TEXTO_FRACO, false));
        campoIpPlaca = campo(cPlacaWifi, null, null, "IP da placa", "", false);
        campoIpPlaca.setHint("Ex.: 192.168.1.50 (ou toque em Procurar)");
        campoIpPlaca.setSingleLine(true);
        campoIpPlaca.setInputType(InputType.TYPE_CLASS_TEXT);
        campoIpPlaca.setText(getSharedPreferences("ygg-esp32", MODE_PRIVATE)
                .getString("placa_ip", ""));
        statusPlacaWifi = texto("Placa por Wi-Fi: não procurada ainda.",
                14, TEXTO_FRACO, false);
        cPlacaWifi.addView(statusPlacaWifi);
        Button bProcurar = botao("🔎 Procurar placa na rede", true);
        bProcurar.setOnClickListener(v -> procurarPlaca());
        cPlacaWifi.addView(bProcurar);
        bTerminalWifi = botao("🖥️ Ver terminal por Wi-Fi", false);
        bTerminalWifi.setOnClickListener(v -> alternarTerminalWifi());
        cPlacaWifi.addView(bTerminalWifi);
        Button bRegrasWifi = botao("📤 Enviar regras por Wi-Fi", false);
        bRegrasWifi.setOnClickListener(v -> enviarRegrasWifi());
        cPlacaWifi.addView(bRegrasWifi);
        Button bReiniciarWifi = botao("Reiniciar placa por Wi-Fi", false);
        bReiniciarWifi.setOnClickListener(v -> emSegundoPlano(() -> {
            httpPlaca("POST", "/reiniciar", "");
            log("[wifi] Reinício enviado para a placa.");
        }));
        cPlacaWifi.addView(bReiniciarWifi);

        // Mesmas opcoes nos dois caminhos: o editor de regras e um so e
        // muda para a categoria aberta (OTG ou Wi-Fi), sem duplicar estado.
        slotRegrasOtg = new LinearLayout(this);
        slotRegrasOtg.setOrientation(LinearLayout.VERTICAL);
        cOtg.addView(slotRegrasOtg);
        slotRegrasWifi = new LinearLayout(this);
        slotRegrasWifi.setOrientation(LinearLayout.VERTICAL);
        cCategoriaWifi.addView(slotRegrasWifi);
        LinearLayout cRegras = cartao(slotRegrasOtg, "⚙️ Regras", false);
        cartaoRegrasView = (LinearLayout) cRegras.getParent();
        cRegras.addView(texto("Monte: SE acontecer isto → FAÇA aquilo. "
                + "Depois envie para a placa; ela executa sozinha, sem o celular.",
                14, TEXTO_FRACO, false));
        listaRegras = new LinearLayout(this);
        listaRegras.setOrientation(LinearLayout.VERTICAL);
        cRegras.addView(listaRegras);
        Button bNovaLuz = botao("＋ Nova regra: sensor de luz", false);
        bNovaLuz.setOnClickListener(v -> adicionarRegraLuz(null));
        cRegras.addView(bNovaLuz);
        Button bNovoRelogio = botao("＋ Nova regra: relógio (hora)", false);
        bNovoRelogio.setOnClickListener(v -> adicionarRegraRelogio(null));
        cRegras.addView(bNovoRelogio);

        LinearLayout cEnviar = cartao(cOtg, "📤 Enviar para a placa (OTG)", false);
        Button bEnviarTudo = botao("Enviar firmware + regras", true);
        bEnviarTudo.setOnClickListener(v -> enviar(true));
        cEnviar.addView(bEnviarTudo);
        Button bEnviarRegras = botao("Enviar só as regras (config)", false);
        bEnviarRegras.setOnClickListener(v -> enviar(false));
        cEnviar.addView(bEnviarRegras);
        Button bJson = botao("Ver JSON das regras", false);
        bJson.setOnClickListener(v -> mostrarJsonRegras());
        cEnviar.addView(bJson);
        cEnviar.addView(texto("Se o cartao Wi-Fi estiver preenchido e marcado, "
                + "a rede/senha vao junto (arquivo separado, senha oculta).", 13, TEXTO_FRACO, false));
        cEnviar.addView(texto("Sem MicroPython na placa? Ao enviar, o app confirma, "
                + "grava o MicroPython oficial pelo OTG e depois manda as regras. "
                + "Com MicroPython, vai só o Python.",
                13, TEXTO_FRACO, false));

        LinearLayout cEnviarWifi = cartao(cCategoriaWifi,
                "📤 Enviar para a placa (Wi-Fi)", false);
        Button bEnviarRegrasWifi2 = botao("Enviar só as regras por Wi-Fi", true);
        bEnviarRegrasWifi2.setOnClickListener(v -> enviarRegrasWifi());
        cEnviarWifi.addView(bEnviarRegrasWifi2);
        Button bJsonWifi = botao("Ver JSON das regras", false);
        bJsonWifi.setOnClickListener(v -> mostrarJsonRegras());
        cEnviarWifi.addView(bJsonWifi);
        cEnviarWifi.addView(texto("Pelo Wi-Fi vao so as regras (config.json). "
                + "Firmware e MicroPython so pelo cabo, na categoria OTG.",
                13, TEXTO_FRACO, false));

        LinearLayout cConsole = cartao(raiz, "🖥️ Console da placa", false);
        console = texto("", 12, Color.rgb(200, 230, 201), false);
        console.setTypeface(Typeface.MONOSPACE);
        console.setTextIsSelectable(true);
        console.setLineSpacing(0f, 1.15f);
        // Respiro embaixo: a ultima linha nunca fica cortada na borda.
        console.setPadding(dp(4), dp(4), dp(4), dp(16));
        consoleScroll = new ScrollView(this);
        consoleScroll.setNestedScrollingEnabled(true);
        consoleScroll.setFillViewport(true);
        consoleScroll.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(300)));
        consoleScroll.addView(console);
        cConsole.addView(consoleScroll);
        Button bLimpar = botao("Limpar console", false);
        bLimpar.setOnClickListener(v -> console.setText(""));
        cConsole.addView(bLimpar);

        setContentView(scroll);
    }

    /** Move o editor de regras (unico) para a categoria aberta. */
    private void moverRegrasPara(LinearLayout slot) {
        if (cartaoRegrasView == null || slot == null
                || cartaoRegrasView.getParent() == slot) return;
        if (cartaoRegrasView.getParent() instanceof ViewGroup) {
            ((ViewGroup) cartaoRegrasView.getParent()).removeView(cartaoRegrasView);
        }
        slot.addView(cartaoRegrasView);
    }

    private void mostrarJsonRegras() {
        try {
            String json = gerarConfig().toString(2);
            new AlertDialog.Builder(this)
                    .setTitle("config.json")
                    .setMessage(json)
                    .setPositiveButton("Fechar", null)
                    .show();
        } catch (Exception e) {
            Toast.makeText(this, e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    /** Recolhe ou expande todas as secoes e todas as regras de uma vez. */
    private void definirTudoAberto(boolean abrir) {
        for (int i = 0; i < corposSecoes.size(); i++) {
            corposSecoes.get(i).setVisibility(abrir ? View.VISIBLE : View.GONE);
            setasSecoes.get(i).setText(abrir ? "▾" : "▸");
        }
        for (RegraUi r : regras) definirRegraAberta(r, abrir);
        // Forca remedicao: nenhum card fica gigante vazio apos recolher.
        for (LinearLayout corpo : corposSecoes) {
            corpo.requestLayout();
            if (corpo.getParent() instanceof View) {
                ((View) corpo.getParent()).requestLayout();
            }
        }
    }

    private void definirRegraAberta(RegraUi r, boolean abrir) {
        for (int i = 1; i < r.cartao.getChildCount(); i++) {
            r.cartao.getChildAt(i).setVisibility(abrir ? View.VISIBLE : View.GONE);
        }
        if (r.seta != null) r.seta.setText(abrir ? "▾" : "▸");
    }

    private void abrirConfiguracoes() {
        LinearLayout conteudo = new LinearLayout(this);
        conteudo.setOrientation(LinearLayout.VERTICAL);
        conteudo.setPadding(dp(20), dp(8), dp(20), dp(4));
        TextView estadoAtualizar = texto(
                "Versão instalada: " + Atualizador.versaoAtual(this)
                        + ". O botão confere a última versão publicada no GitHub "
                        + "e instala por cima, mantendo as regras salvas.",
                13, TEXTO_FRACO, false);
        conteudo.addView(estadoAtualizar);
        Button bAtualizar = botao("🔄 Atualizar", true);
        bAtualizar.setOnClickListener(v -> {
            bAtualizar.setEnabled(false);
            bAtualizar.setText("⏳ Atualizando…");
            boolean iniciou = emSegundoPlano(() -> {
                try {
                    String resultado = Atualizador.conferirEBaixar(this,
                            textoLog -> runOnUiThread(() -> log(textoLog)));
                    runOnUiThread(() -> {
                        estadoAtualizar.setText(resultado);
                        log("[atualizar] " + resultado);
                    });
                } finally {
                    runOnUiThread(() -> {
                        bAtualizar.setEnabled(true);
                        bAtualizar.setText("🔄 Atualizar");
                    });
                }
            });
            if (!iniciou) {
                bAtualizar.setEnabled(true);
                bAtualizar.setText("🔄 Atualizar");
            }
        });
        conteudo.addView(bAtualizar);
        Button bGithub = botao("Ver projeto no GitHub", false);
        bGithub.setOnClickListener(v -> startActivity(new Intent(
                Intent.ACTION_VIEW, android.net.Uri.parse(Atualizador.URL_ACTIONS))));
        conteudo.addView(bGithub);

        new AlertDialog.Builder(this)
                .setTitle("⚙️ Configurações")
                .setView(conteudo)
                .setPositiveButton("Fechar", null)
                .show();
    }

    private void log(String s) {
        anexarConsole(s + "\n");
    }

    private void anexarConsole(String s) {
        // Log chega de varias threads (Wi-Fi, OTG, segundo plano). Mexer na
        // tela fora da thread principal corrompe a medicao dos cartoes:
        // era o card gigante vazio com a seta de recolhido ao conectar
        // a placa por Wi-Fi. Sempre na thread da tela.
        if (Looper.myLooper() != Looper.getMainLooper()) {
            runOnUiThread(() -> anexarConsole(s));
            return;
        }
        console.append(s);
        // Nao deixa o terminal crescer sem fim (trava a rolagem com o tempo).
        CharSequence atual = console.getText();
        if (atual.length() > 30000) {
            int corte = atual.toString().indexOf('\n', atual.length() - 20000);
            if (corte > 0) console.setText(atual.subSequence(corte + 1, atual.length()));
        }
        // Rola depois do layout do texto novo, ate o fim de verdade:
        // fullScroll sozinho cortava as ultimas linhas.
        consoleScroll.post(() -> {
            console.requestLayout();
            consoleScroll.post(() -> consoleScroll.scrollTo(0, console.getHeight()));
        });
    }

    // ---------------- regras na tela ----------------

    private String valor(JSONObject o, String chave, String padrao) {
        return o == null ? padrao : o.optString(chave, padrao);
    }

    private int indice(JSONObject o, String chave, int padrao) {
        return o == null ? padrao : o.optInt(chave, padrao);
    }

    private boolean marcado(JSONObject o, String chave, boolean padrao) {
        return o == null ? padrao : o.optBoolean(chave, padrao);
    }

    private void cabecalhoRegra(RegraUi r, String titulo) {
        LinearLayout linha = new LinearLayout(this);
        linha.setOrientation(LinearLayout.HORIZONTAL);
        linha.setGravity(Gravity.CENTER_VERTICAL);
        TextView t = texto(titulo, 17, TEXTO, true);
        t.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        linha.addView(t);
        TextView seta = texto("▾", 20, TEXTO_FRACO, true);
        seta.setPadding(dp(8), 0, dp(8), 0);
        r.seta = seta;
        linha.addView(seta);
        View.OnClickListener recolher = v -> {
            boolean abrir = r.cartao.getChildCount() > 1
                    && r.cartao.getChildAt(1).getVisibility() != View.VISIBLE;
            definirRegraAberta(r, abrir);
        };
        t.setOnClickListener(recolher);
        seta.setOnClickListener(recolher);
        Button apagar = new Button(this);
        apagar.setText("🗑️");
        apagar.setAllCaps(false);
        apagar.setBackground(fundoArredondado(Color.rgb(80, 45, 45), 10));
        apagar.setOnClickListener(v -> {
            listaRegras.removeView((View) r.cartao.getParent());
            regras.remove(r);
            salvar();
        });
        linha.addView(apagar);
        r.cartao.addView(linha);
    }

    private RegraUi novaRegra(String tipo, String titulo) {
        RegraUi r = new RegraUi();
        r.tipo = tipo;
        r.cartao = cartao(listaRegras, null);
        cabecalhoRegra(r, titulo);
        regras.add(r);
        return r;
    }

    private void adicionarRegraLuz(JSONObject salvo) {
        RegraUi r = novaRegra("luz", "💡 Sensor de luz");
        campo(r.cartao, r, "nome", "Nome da regra",
                valor(salvo, "nome", "Luz acende a saída"), false);
        campo(r.cartao, r, "pino_sensor", "Sensor de luz no pino (ADC, ex.: 4)",
                valor(salvo, "pino_sensor", "4"), true);
        escolha(r.cartao, r, "operador", "SE a luz for…",
                new String[]{"maior que", "menor que"}, indice(salvo, "operador", 0));
        campo(r.cartao, r, "valor", "…este valor (0 a 4095)",
                valor(salvo, "valor", "2000"), true);
        escolha(r.cartao, r, "acao", "ENTÃO…",
                new String[]{"Ligar pino", "Desligar pino"}, indice(salvo, "acao", 0));
        campo(r.cartao, r, "pino_saida", "Pino de saída (LED/relé, ex.: 5)",
                valor(salvo, "pino_saida", "5"), true);
        caixa(r.cartao, r, "voltar", "Voltar ao contrário quando sair da condição",
                marcado(salvo, "voltar", true));
        caixa(r.cartao, r, "mostrar", "Mostrar leitura do sensor no console (a cada 5 s)",
                marcado(salvo, "mostrar", true));
    }

    private void adicionarRegraRelogio(JSONObject salvo) {
        RegraUi r = novaRegra("relogio", "🕐 Relógio (hora)");
        campo(r.cartao, r, "nome", "Nome da regra",
                valor(salvo, "nome", "Ligar na hora"), false);
        EditText hora = campo(r.cartao, r, "hora", "SE o relógio marcar (HH:MM)",
                valor(salvo, "hora", "18:00"), false);
        Button escolher = botao("Escolher hora no relógio", false);
        escolher.setOnClickListener(v -> {
            int[] hm = lerHora(hora.getText().toString(), 18, 0);
            new TimePickerDialog(this, (view, h, m) ->
                    hora.setText(String.format(Locale.US, "%02d:%02d", h, m)),
                    hm[0], hm[1], true).show();
        });
        r.cartao.addView(escolher);
        escolha(r.cartao, r, "acao", "ENTÃO…",
                new String[]{"Ligar pino", "Desligar pino"}, indice(salvo, "acao", 0));
        campo(r.cartao, r, "pino_saida", "Pino de saída (LED/relé, ex.: 5)",
                valor(salvo, "pino_saida", "5"), true);
        campo(r.cartao, r, "desligar_depois",
                "Desligar depois de quantos minutos? (0 = não desligar)",
                valor(salvo, "desligar_depois", "0"), true);
        r.cartao.addView(texto("A hora do celular vai junto no envio. "
                + "Se a placa ficar sem energia, envie de novo para acertar o relógio dela.",
                13, TEXTO_FRACO, false));
    }

    private int[] lerHora(String s, int hPadrao, int mPadrao) {
        try {
            String[] p = s.trim().split(":");
            int h = Integer.parseInt(p[0]);
            int m = Integer.parseInt(p[1]);
            if (h < 0 || h > 23 || m < 0 || m > 59) throw new NumberFormatException();
            return new int[]{h, m};
        } catch (Exception e) {
            return new int[]{hPadrao, mPadrao};
        }
    }

    // ---------------- Wi-Fi da placa (segredo, fora das regras) ----------------

    private void carregarWifiSalvo() {
        SharedPreferences prefs = getSharedPreferences("ygg-esp32", MODE_PRIVATE);
        campoWifiSsid.setText(prefs.getString("wifi_ssid", ""));
        boolean lembrar = prefs.getBoolean("wifi_lembrar_senha", false);
        caixaWifiLembrar.setChecked(lembrar);
        caixaWifiIncluir.setChecked(prefs.getBoolean("wifi_incluir", true));
        if (lembrar) campoWifiSenha.setText(prefs.getString("wifi_senha", ""));
        if (campoIpPlaca != null) campoIpPlaca.setText(prefs.getString("placa_ip", ""));
    }

    private void salvarWifiPrefs() {
        SharedPreferences.Editor e = getSharedPreferences("ygg-esp32", MODE_PRIVATE).edit();
        e.putString("wifi_ssid", campoWifiSsid.getText().toString().trim());
        if (campoIpPlaca != null) {
            e.putString("placa_ip", campoIpPlaca.getText().toString().trim());
        }
        e.putBoolean("wifi_incluir", caixaWifiIncluir.isChecked());
        e.putBoolean("wifi_lembrar_senha", caixaWifiLembrar.isChecked());
        if (caixaWifiLembrar.isChecked()) {
            e.putString("wifi_senha", campoWifiSenha.getText().toString());
        } else {
            e.remove("wifi_senha");
        }
        e.apply();
    }

    /** Le e valida o cartao Wi-Fi. Retorna null se nao e para enviar. */
    private WifiConfig lerWifiParaEnviar(boolean obrigatorio) throws Exception {
        String ssid = campoWifiSsid.getText().toString().trim();
        String senha = campoWifiSenha.getText().toString();
        if (ssid.isEmpty()) {
            if (obrigatorio) throw new Exception("Preencha o nome da rede (SSID) do Wi-Fi");
            return null;
        }
        if (ssid.getBytes(StandardCharsets.UTF_8).length > 32) {
            throw new Exception("Nome da rede muito longo (maximo 32 bytes)");
        }
        if (!senha.isEmpty() && (senha.length() < 8 || senha.length() > 63)) {
            throw new Exception("Senha do Wi-Fi deve ter de 8 a 63 caracteres "
                    + "(ou ficar vazia em rede aberta)");
        }
        return new WifiConfig(ssid, senha);
    }

    private void enviarSoWifi() {
        final WifiConfig wifi;
        try {
            wifi = lerWifiParaEnviar(true);
        } catch (Exception e) {
            Toast.makeText(this, e.getMessage(), Toast.LENGTH_LONG).show();
            return;
        }
        salvarWifiPrefs();
        emSegundoPlano(() -> {
            exigirConexao();
            if (detectarMicroPython() == null) {
                throw new Exception("Sem MicroPython na placa. Envie as regras "
                        + "(o app instala o MicroPython) ou grave pelo cartão MicroPython.");
            }
            log("[app] Enviando Wi-Fi (senha oculta)…");
            entrarRawRepl();
            gravarSegredosWifi(wifi);
            sairRawReplEReiniciar();
            log("[app] Wi-Fi enviado. Placa reiniciando — veja o IP no console.");
            runOnUiThread(() -> Toast.makeText(this,
                    "Wi-Fi enviado! A placa reiniciou.", Toast.LENGTH_LONG).show());
        });
    }

    private void confirmarApagarWifi() {
        new AlertDialog.Builder(this)
                .setTitle("Apagar Wi-Fi da placa?")
                .setMessage("A placa esquece a rede e a senha salvas nela "
                        + "(configuracao de MQTT e mantida) e reinicia.")
                .setNegativeButton("Cancelar", null)
                .setPositiveButton("Apagar", (d, w) -> emSegundoPlano(() -> {
                    exigirConexao();
                    log("[app] Apagando Wi-Fi da placa…");
                    entrarRawRepl();
                    gravarSegredosWifi(new WifiConfig("", ""));
                    sairRawReplEReiniciar();
                    log("[app] Wi-Fi apagado da placa. Reiniciando…");
                }))
                .show();
    }

    /**
     * Grava WIFI_SSID/WIFI_SENHA no segredos.py da placa, preservando o resto
     * (MQTT etc.) que ja estiver la. Console silenciado e buffer limpo para a
     * senha nao aparecer nem codificada em log/print.
     */
    private void gravarSegredosWifi(WifiConfig wifi) throws Exception {
        String ssidB64 = Base64.encodeToString(
                wifi.ssid.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
        String senhaB64 = Base64.encodeToString(
                wifi.senha.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
        String script = "import ubinascii\n"
                + "_d={}\n"
                + "try:\n"
                + " exec(open('segredos.py').read(),{},_d)\n"
                + "except Exception:\n"
                + " pass\n"
                + "_d['WIFI_SSID']=ubinascii.a2b_base64('" + ssidB64 + "').decode()\n"
                + "_d['WIFI_SENHA']=ubinascii.a2b_base64('" + senhaB64 + "').decode()\n"
                + "_f=open('segredos.py','w')\n"
                + "for _k in sorted(_d):\n"
                + " if not _k.startswith('_'):\n"
                + "  _f.write(_k+'='+repr(_d[_k])+'\\n')\n"
                + "_f.close()\n"
                + "print('OK segredos.py')\n";
        silenciarConsole = true;
        try {
            serial.marcarRx();
            serial.escrever(script);
            serial.escrever("\u0004"); // Ctrl-D: executa no raw REPL
            if (!serial.esperarPor("OK segredos.py", 30000)) {
                throw new Exception("Falha ao gravar o Wi-Fi na placa");
            }
            serial.esperarPor(">", 3000);
            Thread.sleep(300); // deixa o eco terminar ainda silenciado
            serial.limparRx();
        } finally {
            silenciarConsole = false;
        }
        log("[app] Wi-Fi gravado na placa (senha oculta)");
    }

    private void sairRawReplEReiniciar() throws Exception {
        serial.escrever("\u0002"); // sair do raw REPL
        Thread.sleep(300);
        serial.escrever("import machine; machine.reset()\r\n");
    }


    // ---------------- placa por Wi-Fi (terminal e regras, rede local) ----------------

    private String ipPlaca() throws Exception {
        String ip = campoIpPlaca.getText().toString().trim();
        if (ip.isEmpty()) {
            throw new Exception("Preencha o IP da placa ou toque em Procurar placa na rede");
        }
        return ip;
    }

    private void statusPlaca(String s) {
        runOnUiThread(() -> statusPlacaWifi.setText(s));
    }

    /** HTTP simples para a placa na rede local (porta 8080, sem senha por enquanto). */
    private String httpPlaca(String metodo, String caminho, String corpo) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(
                "http://" + ipPlaca() + ":8080" + caminho).openConnection();
        c.setConnectTimeout(4000);
        c.setReadTimeout(6000);
        c.setRequestMethod(metodo);
        if ("POST".equals(metodo)) {
            byte[] dados = corpo.getBytes(StandardCharsets.UTF_8);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            c.setFixedLengthStreamingMode(dados.length);
            try (OutputStream out = c.getOutputStream()) { out.write(dados); }
        }
        int codigo = c.getResponseCode();
        InputStream in = codigo >= 400 ? c.getErrorStream() : c.getInputStream();
        String resposta = "";
        if (in != null) {
            try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                resposta = new String(out.toByteArray(), StandardCharsets.UTF_8);
            }
        }
        if (codigo >= 400) {
            throw new Exception("Placa respondeu " + codigo + ": " + resposta);
        }
        return resposta;
    }

    /** Descoberta UDP: pergunta na rede, a placa responde nome+IP. */
    private void procurarPlaca() {
        emSegundoPlano(() -> {
            statusPlaca("Procurando placa na rede…");
            log("[wifi] Procurando placa na rede (UDP 8266)…");
            try (DatagramSocket udp = new DatagramSocket()) {
                udp.setBroadcast(true);
                udp.setSoTimeout(3000);
                byte[] pergunta = "YGG-ESP32?".getBytes(StandardCharsets.UTF_8);
                udp.send(new DatagramPacket(pergunta, pergunta.length,
                        InetAddress.getByName("255.255.255.255"), 8266));
                byte[] buf = new byte[256];
                DatagramPacket resposta = new DatagramPacket(buf, buf.length);
                udp.receive(resposta);
                String texto = new String(resposta.getData(), 0, resposta.getLength(),
                        StandardCharsets.UTF_8);
                String[] partes = texto.split("\\|");
                if (partes.length < 3 || !"YGG-ESP32".equals(partes[0])) {
                    throw new Exception("Resposta estranha na rede: " + texto);
                }
                String nome = partes[1];
                String ip = partes[2].trim();
                runOnUiThread(() -> campoIpPlaca.setText(ip));
                salvarWifiPrefs();
                statusPlaca("Placa encontrada: " + nome + " — " + ip);
                log("[wifi] Placa encontrada: " + nome + " em " + ip);
            } catch (java.net.SocketTimeoutException e) {
                statusPlaca("Nenhuma placa respondeu. Confira: mesma rede Wi-Fi, "
                        + "placa ligada e firmware atualizado pelo OTG uma vez.");
                log("[wifi] Nenhuma placa respondeu na descoberta.");
            }
        });
    }

    private void alternarTerminalWifi() {
        if (terminalWifiLigado) {
            terminalWifiLigado = false;
            bTerminalWifi.setText("🖥️ Ver terminal por Wi-Fi");
            statusPlaca("Terminal por Wi-Fi desligado.");
            return;
        }
        final String ip;
        try {
            ip = ipPlaca();
        } catch (Exception e) {
            Toast.makeText(this, e.getMessage(), Toast.LENGTH_LONG).show();
            return;
        }
        salvarWifiPrefs();
        terminalWifiLigado = true;
        ultimoLogWifi = 0;
        bTerminalWifi.setText("⏹️ Parar terminal por Wi-Fi");
        statusPlaca("Terminal por Wi-Fi ligado (" + ip + ") — veja o Console abaixo.");
        log("[wifi] Terminal por Wi-Fi ligado: " + ip);
        new Thread(() -> {
            int falhas = 0;
            while (terminalWifiLigado) {
                try {
                    JSONObject r = new JSONObject(
                            httpPlaca("GET", "/log?desde=" + ultimoLogWifi, ""));
                    int ultimo = r.optInt("ultimo", ultimoLogWifi);
                    if (ultimo < ultimoLogWifi) ultimoLogWifi = 0; // placa reiniciou
                    JSONArray linhas = r.optJSONArray("linhas");
                    if (linhas != null) {
                        for (int i = 0; i < linhas.length(); i++) {
                            JSONArray linha = linhas.getJSONArray(i);
                            ultimoLogWifi = Math.max(ultimoLogWifi, linha.getInt(0));
                            log("[wifi] " + linha.getString(1));
                        }
                    }
                    falhas = 0;
                    Thread.sleep(1500);
                } catch (Exception e) {
                    if (!terminalWifiLigado) break;
                    falhas++;
                    if (falhas == 1) {
                        log("[wifi] Terminal sem resposta (" + e.getMessage()
                                + ") — tentando de novo…");
                    }
                    if (falhas >= 10) {
                        terminalWifiLigado = false;
                        runOnUiThread(() -> {
                            bTerminalWifi.setText("🖥️ Ver terminal por Wi-Fi");
                            statusPlaca("Terminal por Wi-Fi parou: placa nao respondeu. "
                                    + "Confira o IP e a rede.");
                        });
                        log("[wifi] Terminal por Wi-Fi parou (placa nao respondeu).");
                        break;
                    }
                    try { Thread.sleep(2000); } catch (InterruptedException ignored) { }
                }
            }
        }, "ygg-terminal-wifi").start();
    }

    private void enviarRegrasWifi() {
        final JSONObject cfg;
        try {
            ipPlaca();
            cfg = gerarConfig();
        } catch (Exception e) {
            Toast.makeText(this, e.getMessage(), Toast.LENGTH_LONG).show();
            return;
        }
        salvar();
        salvarWifiPrefs();
        emSegundoPlano(() -> {
            log("[wifi] Enviando regras por Wi-Fi…");
            String resposta = httpPlaca("POST", "/config", cfg.toString());
            ultimoLogWifi = 0; // a placa reinicia com as regras novas
            log("[wifi] Regras enviadas por Wi-Fi: " + resposta
                    + " — placa reiniciando.");
            statusPlaca("Regras enviadas por Wi-Fi. Placa reiniciando…");
            runOnUiThread(() -> Toast.makeText(this,
                    "Regras enviadas por Wi-Fi! A placa reiniciou.",
                    Toast.LENGTH_LONG).show());
        });
    }

    // ---------------- gerar config.json ----------------

    private int lerPino(RegraUi r, String chave) throws Exception {
        String s = r.campos.get(chave).getText().toString().trim();
        int pino;
        try {
            pino = Integer.parseInt(s);
        } catch (Exception e) {
            throw new Exception("Pino inválido: \"" + s + "\"");
        }
        if (pino < 0 || pino > 48) throw new Exception("Pino fora da faixa: " + pino);
        return pino;
    }

    private JSONObject regraJson(String id, String nome, JSONObject gatilho, JSONArray acoes)
            throws JSONException {
        JSONObject r = new JSONObject();
        r.put("id", id);
        r.put("nome", nome);
        r.put("ativo", true);
        r.put("gatilho", gatilho);
        r.put("condicoes", new JSONArray());
        r.put("acoes", acoes);
        return r;
    }

    private JSONObject acaoPino(boolean ligar, int pino) throws JSONException {
        JSONObject a = new JSONObject();
        a.put("tipo", ligar ? "gpio_ligar" : "gpio_desligar");
        a.put("pino", pino);
        return a;
    }

    private JSONObject gerarConfig() throws Exception {
        JSONArray lista = new JSONArray();
        int n = 0;
        for (RegraUi r : regras) {
            n++;
            String nome = r.campos.get("nome").getText().toString().trim();
            if (nome.isEmpty()) nome = "Regra " + n;
            int pinoSaida = lerPino(r, "pino_saida");
            boolean ligar = r.escolhas.get("acao").getSelectedItemPosition() == 0;
            if ("luz".equals(r.tipo)) {
                int pinoSensor = lerPino(r, "pino_sensor");
                int valorSensor;
                try {
                    valorSensor = Integer.parseInt(
                            r.campos.get("valor").getText().toString().trim());
                } catch (Exception e) {
                    throw new Exception("Valor do sensor inválido na regra \"" + nome + "\"");
                }
                if (valorSensor < 0 || valorSensor > 4095) {
                    throw new Exception("Valor do sensor deve ser 0 a 4095 (\"" + nome + "\")");
                }
                boolean maior = r.escolhas.get("operador").getSelectedItemPosition() == 0;
                JSONObject g = new JSONObject();
                g.put("tipo", "analogico");
                g.put("pino", pinoSensor);
                g.put("op", maior ? ">" : "<");
                g.put("valor", valorSensor);
                JSONArray acoes = new JSONArray();
                acoes.put(acaoPino(ligar, pinoSaida));
                JSONObject reg = new JSONObject();
                reg.put("tipo", "registrar");
                reg.put("texto", "Luz pino " + pinoSensor + " = {sensor_" + pinoSensor + "}");
                acoes.put(reg);
                lista.put(regraJson("regra-" + n, nome, g, acoes));
                if (r.caixas.get("voltar").isChecked()) {
                    JSONObject g2 = new JSONObject();
                    g2.put("tipo", "analogico");
                    g2.put("pino", pinoSensor);
                    g2.put("op", maior ? "<=" : ">=");
                    g2.put("valor", valorSensor);
                    JSONArray acoes2 = new JSONArray();
                    acoes2.put(acaoPino(!ligar, pinoSaida));
                    lista.put(regraJson("regra-" + n + "-volta", nome + " (volta)", g2, acoes2));
                }
                if (r.caixas.get("mostrar").isChecked()) {
                    JSONObject g3 = new JSONObject();
                    g3.put("tipo", "intervalo");
                    g3.put("segundos", 5);
                    g3.put("ao_ligar", true);
                    JSONObject cond = new JSONObject();
                    cond.put("tipo", "analogico");
                    cond.put("pino", pinoSensor);
                    cond.put("op", ">=");
                    cond.put("valor", 0);
                    JSONArray acoes3 = new JSONArray();
                    JSONObject reg3 = new JSONObject();
                    reg3.put("tipo", "registrar");
                    reg3.put("texto", "Leitura luz pino " + pinoSensor
                            + " = {sensor_" + pinoSensor + "}");
                    acoes3.put(reg3);
                    JSONObject leitura = regraJson("regra-" + n + "-leitura",
                            nome + " (leitura)", g3, acoes3);
                    leitura.put("condicoes", new JSONArray().put(cond));
                    lista.put(leitura);
                }
            } else {
                int[] hm = lerHora(r.campos.get("hora").getText().toString(), -1, -1);
                if (hm[0] < 0) throw new Exception("Hora inválida na regra \"" + nome + "\" (use HH:MM)");
                JSONObject g = new JSONObject();
                g.put("tipo", "horario");
                g.put("hora", String.format(Locale.US, "%02d:%02d", hm[0], hm[1]));
                JSONArray acoes = new JSONArray();
                acoes.put(acaoPino(ligar, pinoSaida));
                lista.put(regraJson("regra-" + n, nome, g, acoes));
                int depois = 0;
                try {
                    depois = Integer.parseInt(
                            r.campos.get("desligar_depois").getText().toString().trim());
                } catch (Exception ignored) { }
                if (depois > 0) {
                    int total = (hm[0] * 60 + hm[1] + depois) % (24 * 60);
                    JSONObject g2 = new JSONObject();
                    g2.put("tipo", "horario");
                    g2.put("hora", String.format(Locale.US, "%02d:%02d", total / 60, total % 60));
                    JSONArray acoes2 = new JSONArray();
                    acoes2.put(acaoPino(!ligar, pinoSaida));
                    lista.put(regraJson("regra-" + n + "-depois",
                            nome + " (depois de " + depois + " min)", g2, acoes2));
                }
            }
        }
        if (lista.length() == 0) throw new Exception("Nenhuma regra para enviar");

        JSONObject cfg = new JSONObject();
        cfg.put("schema", "ygg-esp32/1");
        JSONObject disp = new JSONObject();
        disp.put("id", "ygg-esp32-01");
        disp.put("nome", "ESP32-S3 (Yggdrasil Esp32)");
        cfg.put("dispositivo", disp);
        cfg.put("variaveis", new JSONObject());
        // Hora atual do celular: acerta o relogio da placa no envio.
        Calendar agora = Calendar.getInstance();
        JSONArray dt = new JSONArray();
        dt.put(agora.get(Calendar.YEAR));
        dt.put(agora.get(Calendar.MONTH) + 1);
        dt.put(agora.get(Calendar.DAY_OF_MONTH));
        int diaSemana = (agora.get(Calendar.DAY_OF_WEEK) + 5) % 7; // 0=segunda
        dt.put(diaSemana);
        dt.put(agora.get(Calendar.HOUR_OF_DAY));
        dt.put(agora.get(Calendar.MINUTE));
        dt.put(agora.get(Calendar.SECOND));
        dt.put(0);
        JSONObject relogio = new JSONObject();
        relogio.put("datetime", dt);
        relogio.put("fuso_horas", agora.getTimeZone().getOffset(agora.getTimeInMillis()) / 3600000);
        cfg.put("relogio", relogio);
        cfg.put("regras", lista);
        return cfg;
    }

    // ---------------- salvar / carregar editor ----------------

    private void salvar() {
        try {
            JSONArray arr = new JSONArray();
            for (RegraUi r : regras) {
                JSONObject o = new JSONObject();
                o.put("tipo", r.tipo);
                for (Map.Entry<String, EditText> e : r.campos.entrySet()) {
                    o.put(e.getKey(), e.getValue().getText().toString());
                }
                for (Map.Entry<String, Spinner> e : r.escolhas.entrySet()) {
                    o.put(e.getKey(), e.getValue().getSelectedItemPosition());
                }
                for (Map.Entry<String, CheckBox> e : r.caixas.entrySet()) {
                    o.put(e.getKey(), e.getValue().isChecked());
                }
                arr.put(o);
            }
            getSharedPreferences("ygg-esp32", MODE_PRIVATE).edit()
                    .putString("regras", arr.toString()).apply();
        } catch (Exception ignored) { }
    }

    private void carregarSalvo() {
        SharedPreferences prefs = getSharedPreferences("ygg-esp32", MODE_PRIVATE);
        String s = prefs.getString("regras", null);
        if (s == null) return;
        try {
            JSONArray arr = new JSONArray(s);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                if ("relogio".equals(o.optString("tipo"))) adicionarRegraRelogio(o);
                else adicionarRegraLuz(o);
            }
        } catch (Exception ignored) { }
    }

    // ---------------- USB / OTG ----------------

    private void registrarReceiverUsb() {
        usbReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (ACAO_USB.equals(intent.getAction())) {
                    UsbDevice d = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                    boolean ok = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                    if (ok && d != null) abrirDispositivo(d);
                    else log("[app] Permissao USB negada.");
                } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(intent.getAction())) {
                    if (operacaoPlaca) {
                        log("[app] Placa reapareceu no USB durante a operação.");
                    } else {
                        log("[app] Dispositivo USB ligado. Tocando em Conectar…");
                        conectar();
                    }
                } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(intent.getAction())) {
                    UsbDevice saiu = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                    UsbDevice atual = serial.getDevice();
                    if (!operacaoPlaca && (saiu == null || atual == null
                            || saiu.getDeviceId() == atual.getDeviceId())) {
                        serial.fechar();
                        statusConexao.setText("Não conectado (cabo retirado)");
                        log("[app] Cabo USB retirado.");
                    }
                }
            }
        };
        IntentFilter filtro = new IntentFilter();
        filtro.addAction(ACAO_USB);
        filtro.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        filtro.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(usbReceiver, filtro, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(usbReceiver, filtro);
        }
    }

    private void conectar() {
        if (usbManager == null) {
            Toast.makeText(this, "USB nao disponivel neste aparelho", Toast.LENGTH_LONG).show();
            return;
        }
        UsbDevice escolhido = null;
        for (UsbDevice d : usbManager.getDeviceList().values()) {
            log("[app] USB visto: " + nomeDispositivo(d));
            if (UsbSerial.ehConhecido(d)) { escolhido = d; break; }
            if (escolhido == null) escolhido = d;
        }
        if (escolhido == null) {
            statusConexao.setText("Nenhum dispositivo USB. Confira o cabo OTG.");
            Toast.makeText(this, "Nenhum ESP32 no OTG. Confira o cabo/adaptador OTG.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        if (usbManager.hasPermission(escolhido)) {
            abrirDispositivo(escolhido);
        } else {
            int flags = PendingIntent.FLAG_UPDATE_CURRENT
                    | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            PendingIntent pi = PendingIntent.getBroadcast(this, 0,
                    new Intent(ACAO_USB).setPackage(getPackageName()), flags);
            usbManager.requestPermission(escolhido, pi);
            statusConexao.setText("Pedindo permissao USB… aceite na janela do Android.");
        }
    }

    private String nomeDispositivo(UsbDevice d) {
        String nome = d.getProductName();
        return String.format(Locale.US, "%s (VID %04X PID %04X)",
                nome == null ? "USB" : nome, d.getVendorId(), d.getProductId());
    }

    private void abrirDispositivo(UsbDevice d) {
        emSegundoPlano(() -> {
            serial.abrir(d);
            runOnUiThread(() -> statusConexao.setText(
                    "Conectado: " + nomeDispositivo(d) + " — " + serial.getTipo() + " 115200"));
            log("[app] Conectado: " + nomeDispositivo(d) + " (" + serial.getTipo() + ")");
            // Acorda o REPL sem resetar: Ctrl-C para o programa, Enter mostra o prompt.
            serial.escrever("\u0003");
            Thread.sleep(300);
            serial.escrever("\r\n");
        });
    }

    private void exigirConexao() throws Exception {
        if (!serial.isAberto()) throw new Exception("Conecte no ESP32 pelo OTG primeiro");
    }

    // ---------------- enviar firmware/config pelo REPL ----------------

    private byte[] lerAsset(String nome) throws Exception {
        try (InputStream in = getAssets().open(nome);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    private void enviar(boolean comFirmware) {
        final JSONObject cfg;
        final WifiConfig wifi;
        try {
            cfg = gerarConfig();
            wifi = caixaWifiIncluir.isChecked() ? lerWifiParaEnviar(false) : null;
        } catch (Exception e) {
            Toast.makeText(this, e.getMessage(), Toast.LENGTH_LONG).show();
            return;
        }
        salvar();
        salvarWifiPrefs();
        emSegundoPlano(() -> {
            exigirConexao();
            boolean comPython = comFirmware;
            String versaoMp = detectarMicroPython();
            if (versaoMp != null) {
                statusMp("MicroPython detectado (" + versaoMp + "). Enviando só Python.");
                log("[app] MicroPython detectado (" + versaoMp + "); enviando só Python.");
            } else {
                statusMp("MicroPython não detectado.");
                if (!confirmarNaTela("Instalar MicroPython?",
                        "Não detectei MicroPython na placa. Para enviar as regras, "
                                + "preciso apagar a placa inteira e gravar o MicroPython "
                                + "oficial do ESP32-S3 pelo cabo OTG. "
                                + "Tudo que estiver na placa será apagado. Continuar?")) {
                    throw new Exception("Cancelado. Nada foi apagado.");
                }
                instalarMicroPythonEaguardar();
                comPython = true; // placa nova precisa de engine.py + main.py
            }
            log("[app] Enviando " + (comPython ? "firmware + regras" : "regras") + "…");
            entrarRawRepl();
            if (comPython) {
                gravarArquivo("engine.py", lerAsset("engine.py"));
                gravarArquivo("main.py", lerAsset("main.py"));
            }
            gravarArquivo("config.json", cfg.toString().getBytes(StandardCharsets.UTF_8));
            if (wifi != null) gravarSegredosWifi(wifi);
            sairRawReplEReiniciar();
            log("[app] Enviado. Placa reiniciando — veja as regras no console.");
            runOnUiThread(() -> Toast.makeText(this,
                    "Enviado! A placa reiniciou com as regras.", Toast.LENGTH_LONG).show());
        });
    }


    // ---------------- MicroPython: detectar / gravar pelo OTG ----------------

    private static final String MP_VERSAO = "v1.29.0";
    private static final String MP_DATA = "20260824";
    private static final String MP_BASE = "https://micropython.org/resources/firmware/";

    private void statusMp(String s) {
        runOnUiThread(() -> {
            if (statusMicroPython != null) statusMicroPython.setText(s);
        });
    }

    private boolean confirmarNaTela(String titulo, String mensagem) {
        CountDownLatch trava = new CountDownLatch(1);
        AtomicBoolean resposta = new AtomicBoolean(false);
        runOnUiThread(() -> new AlertDialog.Builder(this)
                .setTitle(titulo)
                .setMessage(mensagem)
                .setNegativeButton("Cancelar", (d, w) -> trava.countDown())
                .setPositiveButton("Apagar e gravar", (d, w) -> {
                    resposta.set(true);
                    trava.countDown();
                })
                .setOnCancelListener(d -> trava.countDown())
                .show());
        try {
            trava.await(5, TimeUnit.MINUTES);
        } catch (InterruptedException e) {
            return false;
        }
        return resposta.get();
    }

    /**
     * Detecta MicroPython pelo REPL. Retorna a versao (ex.: "1.29.0")
     * ou null se nao responder como MicroPython.
     */
    private String detectarMicroPython() {
        if (!serial.isAberto()) return null;
        try {
            serial.marcarRx();
            serial.escrever("\u0003\u0003");
            Thread.sleep(500);
            serial.escrever("\r\n");
            if (!serial.esperarPor(">>>", 3000)) return null;
            serial.marcarRx();
            serial.escrever("print('YGG_MP', __import__('sys').implementation.name,"
                    + " __import__('sys').implementation.version)\r\n");
            if (!serial.esperarPor("YGG_MP micropython", 4000)) return null;
            String trecho = serial.rxDesdeMarca();
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("YGG_MP micropython \\((\\d+), (\\d+), (\\d+)")
                    .matcher(trecho);
            return m.find() ? m.group(1) + "." + m.group(2) + "." + m.group(3)
                    : "versao desconhecida";
        } catch (Exception e) {
            return null;
        }
    }

    private void detectarMicroPythonNaTela() {
        emSegundoPlano(() -> {
            exigirConexao();
            String versao = detectarMicroPython();
            if (versao != null) {
                statusMp("✅ MicroPython detectado: " + versao
                        + ". Ao enviar regras, vai só o Python.");
                log("[app] MicroPython detectado: " + versao);
            } else {
                statusMp("⚠️ MicroPython não detectado (sem MicroPython ou firmware "
                        + "corrompido). Envie as regras para instalar, ou use "
                        + "Resetar firmware corrompido.");
                log("[app] MicroPython nao detectado no REPL.");
            }
        });
    }

    private void confirmarGravarMicroPython(boolean resetCorrompido) {
        String titulo = resetCorrompido
                ? "Resetar firmware corrompido?" : "Gravar MicroPython?";
        String mensagem = (resetCorrompido
                ? "Vou apagar a placa inteira e reinstalar o MicroPython oficial "
                        + "do ESP32-S3 pelo cabo OTG. "
                : "Vou apagar a placa inteira e gravar o MicroPython oficial "
                        + "do ESP32-S3 pelo cabo OTG. ")
                + "Firmware, arquivos, regras e Wi-Fi salvos na placa serão apagados. "
                + "O chip é detectado antes de apagar: se não for ESP32-S3, nada é apagado.";
        new AlertDialog.Builder(this)
                .setTitle(titulo)
                .setMessage(mensagem)
                .setNegativeButton("Cancelar", null)
                .setPositiveButton("Apagar e gravar", (d, w) -> emSegundoPlano(() -> {
                    exigirConexao();
                    instalarMicroPythonEaguardar();
                    statusMp("✅ MicroPython " + MP_VERSAO + " gravado e respondendo. "
                            + "Agora envie as regras.");
                    runOnUiThread(() -> Toast.makeText(this,
                            "MicroPython gravado! Agora envie as regras.",
                            Toast.LENGTH_LONG).show());
                }))
                .show();
    }

    private String arquivoMicroPython() {
        boolean octal = escolhaVarianteMp != null
                && escolhaVarianteMp.getSelectedItemPosition() == 1;
        return "ESP32_GENERIC_S3" + (octal ? "-SPIRAM_OCT" : "")
                + "-" + MP_DATA + "-" + MP_VERSAO + ".bin";
    }

    private long flashReservaBytes() {
        int pos = escolhaFlashMp == null ? 0 : escolhaFlashMp.getSelectedItemPosition();
        long mb = pos == 1 ? 4 : pos == 2 ? 16 : pos == 3 ? 32 : 8;
        return mb * 1024L * 1024L;
    }

    private void validarImagemMicroPython(byte[] img, String nome) throws Exception {
        if (img.length < 500000 || img.length > 8 * 1024 * 1024) {
            throw new Exception("Imagem do MicroPython com tamanho estranho: "
                    + img.length + " bytes (" + nome + ")");
        }
        if ((img[0] & 0xFF) != 0xE9) {
            throw new Exception("Imagem do MicroPython invalida (sem magic 0xE9)");
        }
        int chipId = (img[12] & 0xFF) | ((img[13] & 0xFF) << 8);
        if (chipId != 9) {
            throw new Exception("Imagem nao e do ESP32-S3 (chip id " + chipId + ")");
        }
    }

    /** Baixa (e guarda em cache) o .bin oficial do micropython.org. */
    private byte[] baixarMicroPython() throws Exception {
        String nome = arquivoMicroPython();
        File cache = new File(getFilesDir(), nome);
        if (cache.isFile() && cache.length() > 500000) {
            byte[] img = java.nio.file.Files.readAllBytes(cache.toPath());
            validarImagemMicroPython(img, nome);
            log("[app] MicroPython oficial em cache: " + nome);
            return img;
        }
        String url = MP_BASE + nome;
        log("[app] Baixando MicroPython oficial " + MP_VERSAO + ": " + url);
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(20000);
        conn.setReadTimeout(60000);
        conn.setRequestProperty("User-Agent", "Yggdrasil-Esp32");
        if (conn.getResponseCode() != 200) {
            throw new Exception("Download do MicroPython falhou (HTTP "
                    + conn.getResponseCode() + "). Confira a internet do celular.");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = conn.getInputStream()) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
        byte[] img = out.toByteArray();
        validarImagemMicroPython(img, nome);
        File tmp = new File(getFilesDir(), nome + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(img);
        }
        if (!tmp.renameTo(cache)) tmp.delete();
        log("[app] MicroPython baixado: " + nome + " (" + img.length + " bytes)");
        return img;
    }

    /** Ajusta o nibble de tamanho da flash no cabecalho do bootloader. */
    private void ajustarCabecalhoFlash(byte[] img, long flashBytes) {
        int codigo = flashBytes >= 32L * 1024 * 1024 ? 5
                : flashBytes >= 16L * 1024 * 1024 ? 4
                : flashBytes >= 8L * 1024 * 1024 ? 3
                : flashBytes >= 4L * 1024 * 1024 ? 2 : 1;
        img[3] = (byte) ((codigo << 4) | (img[3] & 0x0F));
    }

    private UsbDevice procurarDispositivoUsb() {
        UsbDevice reserva = null;
        for (UsbDevice d : usbManager.getDeviceList().values()) {
            if (UsbSerial.ehConhecido(d)) return d;
            if (reserva == null) reserva = d;
        }
        return reserva;
    }

    /** Espera a placa (re)aparecer no USB e abre a serial de novo. */
    private boolean reabrirPlaca(long timeoutMs) {
        long fim = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < fim) {
            UsbDevice d = procurarDispositivoUsb();
            if (d != null && usbManager.hasPermission(d)) {
                try {
                    serial.abrir(d);
                    runOnUiThread(() -> statusConexao.setText(
                            "Conectado: " + nomeDispositivo(d) + " — "
                                    + serial.getTipo() + " 115200"));
                    return true;
                } catch (Exception ignorado) {
                    // placa ainda enumerando; tenta de novo
                }
            }
            try { Thread.sleep(500); } catch (InterruptedException e) { return false; }
        }
        return false;
    }

    /**
     * Instala o MicroPython oficial apagando a flash inteira e espera a
     * placa voltar respondendo no REPL. Chip detectado antes de apagar.
     */
    private void instalarMicroPythonEaguardar() throws Exception {
        byte[] imagem = baixarMicroPython();
        operacaoPlaca = true;
        silenciarConsole = true;
        try {
            // Se ainda houver MicroPython vivo, ele mesmo entra no bootloader.
            if (detectarMicroPython() != null) {
                try {
                    serial.escrever("import machine; machine.bootloader()\r\n");
                    Thread.sleep(800);
                } catch (Exception ignorado) { }
            }
            serial.setModoBruto(true);
            EspRomFlasher gravador = new EspRomFlasher(new EspRomFlasher.Link() {
                @Override public void write(byte[] bytes) throws java.io.IOException {
                    serial.escrever(bytes);
                }
                @Override public byte[] readSome(long timeoutMs) {
                    return serial.lerBruto(timeoutMs);
                }
            }, (mensagem, percentual) -> {
                if (percentual == 0 || percentual == 100 || percentual % 10 == 0) {
                    log("[gravador] " + mensagem
                            + (percentual > 0 && percentual < 100
                                    ? " (" + percentual + "%)" : ""));
                }
                statusMp("Gravando MicroPython… " + percentual + "%");
            });

            boolean sincronizou = false;
            try {
                log("[gravador] Resetando para o modo de gravacao…");
                serial.resetBootloader();
                gravador.sync(5);
                sincronizou = true;
            } catch (Exception primeira) {
                log("[gravador] Sem resposta ainda. Se a placa nao entrar sozinha, "
                        + "segure BOOT, ligue o cabo OTG e solte o BOOT. Esperando…");
            }
            long limite = System.currentTimeMillis() + 60000;
            while (!sincronizou && System.currentTimeMillis() < limite) {
                if (!serial.isAberto() && !reabrirPlaca(5000)) continue;
                serial.setModoBruto(true);
                try {
                    gravador.sync(3);
                    sincronizou = true;
                } catch (Exception ignorado) {
                    // Conexao pode ter morrido na reenumeracao (BOOT + cabo,
                    // machine.bootloader): fecha e reabre antes de repetir.
                    serial.fechar();
                    if (reabrirPlaca(5000)) {
                        serial.setModoBruto(true);
                        try { serial.resetBootloader(); } catch (Exception ignorado2) { }
                    }
                    Thread.sleep(1000);
                }
            }
            if (!sincronizou) {
                throw new Exception("A placa nao entrou no modo de gravacao. "
                        + "Segure o botao BOOT, ligue o cabo OTG, solte o BOOT "
                        + "e tente de novo. Nada foi apagado.");
            }

            String chip = gravador.detectarEsp32s3();
            log("[gravador] Chip detectado: " + chip);
            statusMp("Chip detectado: " + chip + ". Gravando MicroPython…");
            gravador.desligarWatchdogs();
            gravador.spiAttach();
            long flashDetectada = gravador.detectarFlashBytes();
            long flashBytes = flashDetectada > 0 ? flashDetectada : flashReservaBytes();
            log("[gravador] Flash: " + (flashBytes / (1024 * 1024)) + " MB"
                    + (flashDetectada > 0 ? " (detectada)" : " (escolhida na tela)"));
            gravador.spiSetParams(flashBytes);
            byte[] img = imagem.clone();
            ajustarCabecalhoFlash(img, flashBytes);
            gravador.gravarApagandoTudo(img, flashBytes,
                    "MicroPython " + MP_VERSAO);
            gravador.limparForceDownloadBoot();
            log("[gravador] MicroPython gravado. Reiniciando a placa…");
            try { serial.resetNormal(); } catch (Exception ignorado) { }
        } catch (Exception e) {
            operacaoPlaca = false;
            throw e;
        } finally {
            serial.setModoBruto(false);
            silenciarConsole = false;
        }

        // Espera a placa voltar (pode reenumerar com outro PID) e responder.
        long limite = System.currentTimeMillis() + 60000;
        while (System.currentTimeMillis() < limite) {
            if (!serial.isAberto()) reabrirPlaca(5000);
            String versao = detectarMicroPython();
            if (versao != null) {
                operacaoPlaca = false;
                statusMp("✅ MicroPython " + versao + " gravado e respondendo.");
                log("[app] MicroPython " + versao + " respondendo no REPL.");
                return;
            }
            Thread.sleep(1000);
            // Conexao velha pode ter morrido na reenumeracao: fecha e reabre.
            serial.fechar();
            reabrirPlaca(5000);
        }
        operacaoPlaca = false;
        throw new Exception("MicroPython gravado, mas a placa nao respondeu no REPL. "
                + "Aperte RST na placa (ou tire e ligue o cabo), toque em Conectar "
                + "e envie as regras.");
    }

    private void entrarRawRepl() throws Exception {
        serial.marcarRx();
        serial.escrever("\u0003\u0003"); // Ctrl-C: para o programa atual
        Thread.sleep(500);
        serial.escrever("\r\n");
        serial.esperarPor(">>>", 3000);
        serial.marcarRx();
        serial.escrever("\u0001"); // Ctrl-A: raw REPL
        if (!serial.esperarPor("raw REPL", 4000)) {
            throw new Exception("A placa nao respondeu no REPL. "
                    + "Ela tem MicroPython gravado? Veja o console.");
        }
        serial.esperarPor(">", 2000);
    }

    private void gravarArquivo(String nome, byte[] dados) throws Exception {
        String b64 = Base64.encodeToString(dados, Base64.NO_WRAP);
        StringBuilder script = new StringBuilder();
        script.append("import ubinascii\n");
        script.append("f=open('").append(nome).append("','wb')\n");
        for (int i = 0; i < b64.length(); i += 512) {
            String parte = b64.substring(i, Math.min(b64.length(), i + 512));
            script.append("f.write(ubinascii.a2b_base64('").append(parte).append("'))\n");
        }
        script.append("f.close()\n");
        script.append("print('OK ").append(nome).append("')\n");
        serial.marcarRx();
        serial.escrever(script.toString());
        serial.escrever("\u0004"); // Ctrl-D: executa no raw REPL
        if (!serial.esperarPor("OK " + nome, 30000)) {
            throw new Exception("Falha ao gravar " + nome + " na placa. Veja o console.");
        }
        serial.esperarPor(">", 3000);
        log("[app] Gravado na placa: " + nome + " (" + dados.length + " bytes)");
    }

    // ---------------- util ----------------

    private interface Tarefa { void rodar() throws Exception; }

    private boolean emSegundoPlano(Tarefa tarefa) {
        if (ocupado) {
            Toast.makeText(this, "Espera terminar o que esta fazendo…", Toast.LENGTH_SHORT).show();
            return false;
        }
        ocupado = true;
        new Thread(() -> {
            try {
                tarefa.rodar();
            } catch (Exception e) {
                runOnUiThread(() -> {
                    log("[app] Erro: " + e.getMessage());
                    Toast.makeText(this, e.getMessage(), Toast.LENGTH_LONG).show();
                });
            } finally {
                ocupado = false;
            }
        }, "ygg-tarefa").start();
        return true;
    }
}
