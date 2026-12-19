package br.yggdrasil.esp32;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Botao Atualizar, igual ao da YGGDRASIL: confere a ultima versao
 * publicada, baixa o APK e instala por cima (mantendo as regras salvas).
 * A fonte aqui e a ultima Release do repositorio proprio no GitHub,
 * publicada pelo workflow a cada build verde na main.
 */
public class Atualizador {
    public static final String REPO = "rafaelsilva1517-cyber/yggdrasil-esp32";
    public static final String URL_REPO = "https://github.com/" + REPO;
    public static final String URL_ACTIONS = URL_REPO + "/actions";
    private static final String URL_API =
            "https://api.github.com/repos/" + REPO + "/releases/latest";
    public static final String ACAO_INSTALAR = "br.yggdrasil.esp32.INSTALAR_ATUALIZACAO";

    public interface Ouvinte {
        void log(String texto);
    }

    public static String versaoAtual(Context ctx) {
        try {
            PackageInfo info = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            return info.versionName == null ? "0" : info.versionName;
        } catch (Exception e) {
            return "0";
        }
    }

    /** Compara "0.2.10" com "0.2.9" numero a numero. */
    static int compararVersoes(String a, String b) {
        String[] pa = a.replaceFirst("^v", "").split("[^0-9]+");
        String[] pb = b.replaceFirst("^v", "").split("[^0-9]+");
        int n = Math.max(pa.length, pb.length);
        for (int i = 0; i < n; i++) {
            int va = i < pa.length && !pa[i].isEmpty() ? Integer.parseInt(pa[i]) : 0;
            int vb = i < pb.length && !pb[i].isEmpty() ? Integer.parseInt(pb[i]) : 0;
            if (va != vb) return Integer.compare(va, vb);
        }
        return 0;
    }

    private static String lerTexto(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestProperty("Accept", "application/vnd.github+json");
        c.setRequestProperty("User-Agent", "Yggdrasil-Esp32");
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        try {
            int codigo = c.getResponseCode();
            if (codigo == 404) {
                throw new Exception("Nenhuma versao publicada ainda no GitHub.");
            }
            if (codigo != 200) {
                throw new Exception("GitHub respondeu " + codigo + " ao conferir a versao.");
            }
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(
                    c.getInputStream(), StandardCharsets.UTF_8))) {
                String linha;
                while ((linha = r.readLine()) != null) sb.append(linha);
            }
            return sb.toString();
        } finally {
            c.disconnect();
        }
    }

    /**
     * Confere a ultima release; se for mais nova, baixa e pede a instalacao.
     * Retorna a mensagem para mostrar ao Rafael.
     */
    public static String conferirEBaixar(Context ctx, Ouvinte ouvinte) throws Exception {
        String atual = versaoAtual(ctx);
        ouvinte.log("[atualizar] Versao instalada: " + atual + ". Conferindo no GitHub…");
        JSONObject release = new JSONObject(lerTexto(URL_API));
        String tag = release.optString("tag_name", "");
        String nova = tag.replaceFirst("^v", "");
        if (nova.isEmpty()) throw new Exception("Release sem versao no GitHub.");
        if (compararVersoes(nova, atual) <= 0) {
            return "✓ Atualizado — ultima versao (" + atual + ")";
        }
        String urlApk = null;
        JSONArray assets = release.optJSONArray("assets");
        if (assets != null) {
            for (int i = 0; i < assets.length(); i++) {
                JSONObject a = assets.getJSONObject(i);
                if (a.optString("name", "").endsWith(".apk")) {
                    urlApk = a.optString("browser_download_url", null);
                    break;
                }
            }
        }
        if (urlApk == null) throw new Exception("Release " + tag + " sem APK anexado.");
        ouvinte.log("[atualizar] Nova versao " + nova + ". Baixando o APK…");
        byte[] apk = baixar(urlApk);
        ouvinte.log("[atualizar] Baixado (" + apk.length + " bytes). Instalando por cima…");
        instalar(ctx, apk);
        return "⏳ Atualizando para " + nova + " — confirme a instalacao na janela do Android.";
    }

    private static byte[] baixar(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", "Yggdrasil-Esp32");
        c.setConnectTimeout(15000);
        c.setReadTimeout(60000);
        try {
            if (c.getResponseCode() != 200) {
                throw new Exception("Falha ao baixar o APK (HTTP " + c.getResponseCode() + ").");
            }
            try (InputStream in = c.getInputStream();
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                return out.toByteArray();
            }
        } finally {
            c.disconnect();
        }
    }

    private static void instalar(Context ctx, byte[] apk) throws Exception {
        PackageInstaller instalador = ctx.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(ctx.getPackageName());
        int sessaoId = instalador.createSession(params);
        try (PackageInstaller.Session sessao = instalador.openSession(sessaoId)) {
            try (OutputStream out = sessao.openWrite("atualizacao.apk", 0, apk.length)) {
                out.write(apk);
                sessao.fsync(out);
            }
            Intent intent = new Intent(ctx, AtualizacaoReceiver.class)
                    .setAction(ACAO_INSTALAR);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT
                    | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            PendingIntent pi = PendingIntent.getBroadcast(ctx, sessaoId, intent, flags);
            sessao.commit(pi.getIntentSender());
        }
    }
}
