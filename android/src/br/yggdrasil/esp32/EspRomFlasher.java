package br.yggdrasil.esp32;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.Deflater;

/**
 * Gravador do bootloader ROM do ESP32-S3 (protocolo serial/SLIP, sem stub).
 *
 * Adaptado para Java do projeto aberto Droidputer
 * (https://github.com/fcavalcantirj/droidputer), de Felipe Cavalcanti,
 * licenca MIT — ver THIRD_PARTY_NOTICES.md na raiz do repositorio.
 * A sequencia segue o write_flash sem stub do esptool: SYNC, detectar o
 * chip pelo magic, desligar watchdogs, SPI_ATTACH + SPI_SET_PARAMS,
 * FLASH_DEFL_BEGIN/DATA (com fallback FLASH_BEGIN/DATA) e conferencia MD5
 * da regiao gravada. Reset de entrada/saida fica na camada USB.
 */
public class EspRomFlasher {
    public interface Link {
        void write(byte[] bytes) throws IOException;
        /** Bytes recebidos dentro do prazo; vazio se nada chegou. */
        byte[] readSome(long timeoutMs) throws IOException;
    }

    public interface Progresso {
        void onProgresso(String mensagem, int percentual);
    }

    public static class Falha extends IOException {
        public Falha(String mensagem) { super(mensagem); }
    }

    // Opcodes do bootloader ROM (protocolo serial Espressif).
    private static final int OP_FLASH_BEGIN = 0x02;
    private static final int OP_FLASH_DATA = 0x03;
    private static final int OP_SYNC = 0x08;
    private static final int OP_WRITE_REG = 0x09;
    private static final int OP_READ_REG = 0x0A;
    private static final int OP_SPI_SET_PARAMS = 0x0B;
    private static final int OP_SPI_ATTACH = 0x0D;
    private static final int OP_FLASH_DEFL_BEGIN = 0x10;
    private static final int OP_FLASH_DEFL_DATA = 0x11;
    private static final int OP_SPI_FLASH_MD5 = 0x13;

    private static final int BLOCO = 0x400; // FLASH_WRITE_SIZE do ROM
    private static final int STATUS_BYTES = 4; // ESP32-S3
    private static final long REG_MAGIC = 0x40001000L;
    private static final long MAGIC_ESP32S3 = 0x9L;

    // Registradores RTC_CNTL do ESP32-S3 (watchdogs / force download boot).
    private static final long RTC_WDTCONFIG0 = 0x60008098L;
    private static final long RTC_WDTWPROTECT = 0x600080B0L;
    private static final long RTC_WDT_WKEY = 0x50D83AA1L;
    private static final long RTC_SWD_CONF = 0x600080B4L;
    private static final long RTC_SWD_AUTO_FEED = 1L << 31;
    private static final long RTC_SWD_WPROTECT = 0x600080B8L;
    private static final long RTC_SWD_WKEY = 0x8F1D312AL;
    private static final long RTC_OPTION1 = 0x6000812CL;

    // SPI1 (flash): CMD em 0x60002000, buffer W0 em +0x58.
    private static final long SPI1_CMD = 0x60002000L;
    private static final long SPI1_W0 = 0x60002058L;
    private static final long SPI_CMD_READ_ID = 0x10000000L;

    private final Link link;
    private final Progresso progresso;
    private final SlipDecoder decoder = new SlipDecoder();
    private final ArrayDeque<byte[]> pendentes = new ArrayDeque<>();
    private boolean compressaoSuportada = true;

    public EspRomFlasher(Link link, Progresso progresso) {
        this.link = link;
        this.progresso = progresso != null ? progresso : (m, p) -> { };
    }

    // ---------------- SLIP ----------------

    static byte[] slipEncode(byte[] pacote) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(pacote.length + 8);
        out.write(0xC0);
        for (byte b : pacote) {
            int v = b & 0xFF;
            if (v == 0xC0) { out.write(0xDB); out.write(0xDC); }
            else if (v == 0xDB) { out.write(0xDB); out.write(0xDD); }
            else out.write(v);
        }
        out.write(0xC0);
        return out.toByteArray();
    }

    static class SlipDecoder {
        private final ByteArrayOutputStream atual = new ByteArrayOutputStream();
        private boolean emFrame = false;
        private boolean escapando = false;

        List<byte[]> feed(byte[] bytes) {
            List<byte[]> pacotes = new ArrayList<>();
            for (byte b : bytes) {
                int v = b & 0xFF;
                if (v == 0xC0) {
                    if (emFrame && atual.size() > 0) pacotes.add(atual.toByteArray());
                    atual.reset();
                    emFrame = true;
                    escapando = false;
                } else if (!emFrame) {
                    // ruido antes do delimitador (banner de boot) e descartado
                } else if (escapando) {
                    escapando = false;
                    if (v == 0xDC) atual.write(0xC0);
                    else if (v == 0xDD) atual.write(0xDB);
                    else { atual.reset(); emFrame = false; }
                } else if (v == 0xDB) {
                    escapando = true;
                } else {
                    atual.write(v);
                }
            }
            return pacotes;
        }
    }

    // ---------------- protocolo ----------------

    private static void put16(byte[] b, int at, int v) {
        b[at] = (byte) (v & 0xFF);
        b[at + 1] = (byte) ((v >> 8) & 0xFF);
    }

    private static void put32(byte[] b, int at, long v) {
        for (int i = 0; i < 4; i++) b[at + i] = (byte) ((v >> (8 * i)) & 0xFF);
    }

    private static int get16(byte[] b, int at) {
        return (b[at] & 0xFF) | ((b[at + 1] & 0xFF) << 8);
    }

    private static long get32(byte[] b, int at) {
        long v = 0;
        for (int i = 0; i < 4; i++) v |= (long) (b[at + i] & 0xFF) << (8 * i);
        return v;
    }

    private static byte[] u32(long v) {
        byte[] b = new byte[4];
        put32(b, 0, v);
        return b;
    }

    private static byte[] juntar(byte[]... partes) {
        int total = 0;
        for (byte[] p : partes) total += p.length;
        byte[] out = new byte[total];
        int at = 0;
        for (byte[] p : partes) {
            System.arraycopy(p, 0, out, at, p.length);
            at += p.length;
        }
        return out;
    }

    private static int checksum(byte[] dados) {
        int c = 0xEF;
        for (byte b : dados) c ^= b & 0xFF;
        return c & 0xFF;
    }

    private static byte[] pedido(int op, byte[] dados, int soma) {
        byte[] out = new byte[8 + dados.length];
        out[0] = 0x00;
        out[1] = (byte) op;
        put16(out, 2, dados.length);
        put32(out, 4, soma);
        System.arraycopy(dados, 0, out, 8, dados.length);
        return out;
    }

    private static class Resposta {
        int op;
        long valor;
        byte[] payload;
        boolean ok;
        int erro;
    }

    private static Resposta parseResposta(byte[] pacote) {
        if (pacote.length < 8 + STATUS_BYTES || pacote[0] != 0x01) return null;
        int tamanho = get16(pacote, 2);
        int corpo = pacote.length - 8;
        if (tamanho != corpo || corpo < STATUS_BYTES) return null;
        Resposta r = new Resposta();
        r.op = pacote[1] & 0xFF;
        r.valor = get32(pacote, 4);
        r.payload = new byte[corpo - STATUS_BYTES];
        System.arraycopy(pacote, 8, r.payload, 0, r.payload.length);
        r.ok = pacote[pacote.length - STATUS_BYTES] == 0;
        r.erro = pacote[pacote.length - STATUS_BYTES + 1] & 0xFF;
        return r;
    }

    private Resposta aguardar(int op, long timeoutMs) throws IOException {
        long fim = System.currentTimeMillis() + timeoutMs;
        while (true) {
            while (!pendentes.isEmpty()) {
                Resposta r = parseResposta(pendentes.removeFirst());
                if (r != null && r.op == op) return r;
            }
            long resta = fim - System.currentTimeMillis();
            if (resta <= 0) return null;
            byte[] pedaco = link.readSome(Math.min(resta, 200));
            if (pedaco.length > 0) pendentes.addAll(decoder.feed(pedaco));
        }
    }

    private Resposta comando(byte[] pacote, int op, long timeoutMs, String oque)
            throws IOException {
        link.write(slipEncode(pacote));
        Resposta r = aguardar(op, timeoutMs);
        if (r == null) throw new Falha(oque + " nao respondeu (timeout)");
        if (!r.ok) throw new Falha(oque + " falhou (erro ROM 0x"
                + Integer.toHexString(r.erro) + ")");
        return r;
    }

    private void drenar(long quietoMs) throws IOException {
        long fim = System.currentTimeMillis() + quietoMs;
        while (System.currentTimeMillis() < fim) {
            byte[] pedaco = link.readSome(50);
            if (pedaco.length > 0) decoder.feed(pedaco);
        }
        pendentes.clear();
    }

    // ---------------- operacoes ----------------

    public void sync(int tentativas) throws IOException {
        byte[] dados = new byte[36];
        dados[0] = 0x07; dados[1] = 0x07; dados[2] = 0x12; dados[3] = 0x20;
        for (int i = 4; i < dados.length; i++) dados[i] = 0x55;
        for (int t = 0; t < tentativas; t++) {
            link.write(slipEncode(pedido(OP_SYNC, dados, 0)));
            Resposta r = aguardar(OP_SYNC, 150);
            if (r != null) {
                drenar(200); // o ROM responde o SYNC varias vezes
                return;
            }
        }
        throw new Falha("A placa nao entrou no modo de gravacao (bootloader ROM). "
                + "Segure o botao BOOT, ligue o cabo OTG, solte o BOOT e tente de novo.");
    }

    public long lerRegistrador(long endereco) throws IOException {
        Resposta r = comando(pedido(OP_READ_REG, u32(endereco), 0),
                OP_READ_REG, 3000, "READ_REG");
        return r.valor;
    }

    public void escreverRegistrador(long endereco, long valor, long mascara)
            throws IOException {
        comando(pedido(OP_WRITE_REG,
                        juntar(u32(endereco), u32(valor), u32(mascara), u32(0)), 0),
                OP_WRITE_REG, 3000, "WRITE_REG");
    }

    /** Nome do chip pelo magic; null se desconhecido. */
    public static String nomeChip(long magic) {
        if (magic == MAGIC_ESP32S3) return "ESP32-S3";
        if (magic == 0x00F01D83L) return "ESP32";
        if (magic == 0x000007C6L) return "ESP32-S2";
        if (magic == 0x6921506FL || magic == 0x1B31506FL
                || magic == 0x4881606FL || magic == 0x4361606FL) return "ESP32-C3";
        if (magic == 0x2CE0806FL) return "ESP32-C6";
        if (magic == 0xD7B73E80L) return "ESP32-H2";
        if (magic == 0x30E1706FL) return "ESP32-C5";
        if (magic == 0xFFF0C101L) return "ESP8266";
        return null;
    }

    /** Detecta o chip; recusa qualquer um que nao seja ESP32-S3, antes de apagar. */
    public String detectarEsp32s3() throws IOException {
        long magic = lerRegistrador(REG_MAGIC);
        String nome = nomeChip(magic);
        if (magic != MAGIC_ESP32S3) {
            throw new Falha("Chip detectado: " + (nome != null ? nome
                    : "desconhecido (magic 0x" + Long.toHexString(magic) + ")")
                    + ". Este gravador so grava ESP32-S3; nada foi apagado.");
        }
        return nome;
    }

    /** Watchdogs herdados do firmware anterior podem resetar no meio da gravacao. */
    public void desligarWatchdogs() throws IOException {
        escreverRegistrador(RTC_WDTWPROTECT, RTC_WDT_WKEY, 0xFFFFFFFFL);
        escreverRegistrador(RTC_WDTCONFIG0, 0, 0xFFFFFFFFL);
        escreverRegistrador(RTC_WDTWPROTECT, 0, 0xFFFFFFFFL);
        escreverRegistrador(RTC_SWD_WPROTECT, RTC_SWD_WKEY, 0xFFFFFFFFL);
        escreverRegistrador(RTC_SWD_CONF,
                lerRegistrador(RTC_SWD_CONF) | RTC_SWD_AUTO_FEED, 0xFFFFFFFFL);
        escreverRegistrador(RTC_SWD_WPROTECT, 0, 0xFFFFFFFFL);
    }

    public void limparForceDownloadBoot() {
        try {
            escreverRegistrador(RTC_OPTION1, 0, 0x1L);
        } catch (IOException ignorado) {
            // melhor esforco, igual ao esptool
        }
    }

    public void spiAttach() throws IOException {
        comando(pedido(OP_SPI_ATTACH, juntar(u32(0), u32(0)), 0),
                OP_SPI_ATTACH, 3000, "SPI_ATTACH");
    }

    /**
     * Tamanho da flash pelo JEDEC ID (comando READ_ID no SPI1).
     * Retorna 0 se nao der para detectar (quem chama usa o tamanho escolhido).
     */
    public long detectarFlashBytes() {
        try {
            escreverRegistrador(SPI1_W0, 0, 0xFFFFFFFFL);
            escreverRegistrador(SPI1_CMD, SPI_CMD_READ_ID, 0xFFFFFFFFL);
            Thread.sleep(50);
            long id = lerRegistrador(SPI1_W0);
            int expoente = (int) ((id >> 16) & 0xFF);
            if (expoente >= 0x14 && expoente <= 0x1A) {
                return 1L << expoente;
            }
        } catch (Exception ignorado) {
            // deteccao e opcional
        }
        return 0;
    }

    public void spiSetParams(long flashBytes) throws IOException {
        comando(pedido(OP_SPI_SET_PARAMS, juntar(u32(0), u32(flashBytes),
                        u32(0x10000), u32(0x1000), u32(0x100), u32(0xFFFF)), 0),
                OP_SPI_SET_PARAMS, 3000, "SPI_SET_PARAMS");
    }

    static byte[] deflate(byte[] dados) {
        Deflater d = new Deflater(9);
        d.setInput(dados);
        d.finish();
        ByteArrayOutputStream out = new ByteArrayOutputStream(dados.length / 2 + 64);
        byte[] buf = new byte[16384];
        while (!d.finished()) {
            int n = d.deflate(buf);
            out.write(buf, 0, n);
        }
        d.end();
        return out.toByteArray();
    }

    static String md5Hex(byte[] dados) {
        try {
            byte[] digest = MessageDigest.getInstance("MD5").digest(dados);
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Grava a imagem no offset 0 apagando a flash inteira: a imagem e
     * completada com 0xFF ate o tamanho da flash e enviada comprimida
     * (o 0xFF comprime quase nada), entao o FLASH_DEFL_BEGIN apaga tudo.
     */
    public void gravarApagandoTudo(byte[] imagem, long flashBytes, String nome)
            throws IOException {
        if (imagem.length > flashBytes) {
            throw new Falha("Firmware (" + imagem.length + " bytes) nao cabe na flash de "
                    + (flashBytes / (1024 * 1024)) + " MB");
        }
        byte[] completo = new byte[(int) flashBytes];
        System.arraycopy(imagem, 0, completo, 0, imagem.length);
        for (int i = imagem.length; i < completo.length; i++) completo[i] = (byte) 0xFF;
        escreverImagem(completo, 0, nome);
        verificar(completo, 0, nome);
    }

    public void escreverImagem(byte[] dados, long offset, String nome) throws IOException {
        if (compressaoSuportada && escreverComprimido(dados, offset, nome)) return;
        escreverCru(dados, offset, nome);
    }

    private boolean escreverComprimido(byte[] dados, long offset, String nome)
            throws IOException {
        long tamanho = dados.length;
        byte[] comp = deflate(dados);
        long blocos = (comp.length + BLOCO - 1) / BLOCO;
        long blocosApagar = (tamanho + BLOCO - 1) / BLOCO;
        progresso.onProgresso(nome + ": apagando " + (tamanho / (1024 * 1024))
                + " MB e gravando (comprimido " + comp.length + " bytes)…", 0);
        long timeoutBegin = Math.max(10000L, 30000L * (tamanho / 1048576 + 1));
        byte[] begin = pedido(OP_FLASH_DEFL_BEGIN, juntar(
                u32(blocosApagar * BLOCO), u32(blocos), u32(BLOCO),
                u32(offset), u32(0)), 0);
        link.write(slipEncode(begin));
        Resposta r = aguardar(OP_FLASH_DEFL_BEGIN, timeoutBegin);
        if (r == null) throw new Falha("FLASH_DEFL_BEGIN nao respondeu (timeout)");
        if (!r.ok) {
            progresso.onProgresso(nome + ": ROM recusou compressao, gravando sem comprimir…", 0);
            compressaoSuportada = false;
            return false;
        }
        for (long seq = 0; seq < blocos; seq++) {
            int de = (int) (seq * BLOCO);
            int ate = Math.min(de + BLOCO, comp.length);
            byte[] bloco = new byte[ate - de];
            System.arraycopy(comp, de, bloco, 0, bloco.length);
            comando(pedido(OP_FLASH_DEFL_DATA,
                            juntar(u32(bloco.length), u32(seq), u32(0), u32(0), bloco),
                            checksum(bloco)),
                    OP_FLASH_DEFL_DATA, 10000, "FLASH_DEFL_DATA #" + seq);
            if (seq % 16 == 0 || seq == blocos - 1) {
                progresso.onProgresso(nome + ": gravando " + ate + " / " + comp.length
                        + " bytes comprimidos", (int) ((seq + 1) * 100 / blocos));
            }
        }
        return true;
    }

    private void escreverCru(byte[] dados, long offset, String nome) throws IOException {
        long tamanho = dados.length;
        long blocos = (tamanho + BLOCO - 1) / BLOCO;
        progresso.onProgresso(nome + ": apagando e gravando " + tamanho + " bytes…", 0);
        long timeoutBegin = Math.max(10000L, 30000L * (tamanho / 1048576 + 1));
        byte[] begin = pedido(OP_FLASH_BEGIN, juntar(
                u32(blocos * BLOCO), u32(blocos), u32(BLOCO), u32(offset), u32(0)), 0);
        try {
            comando(begin, OP_FLASH_BEGIN, timeoutBegin, "FLASH_BEGIN");
        } catch (Falha e) {
            if (e.getMessage() == null || !e.getMessage().contains("timeout")) throw e;
            progresso.onProgresso(nome + ": FLASH_BEGIN sem resposta, sincronizando e tentando de novo…", 0);
            sync(7);
            comando(begin, OP_FLASH_BEGIN, timeoutBegin, "FLASH_BEGIN (2a tentativa)");
        }
        for (long seq = 0; seq < blocos; seq++) {
            int de = (int) (seq * BLOCO);
            int ate = Math.min(de + BLOCO, dados.length);
            byte[] bloco = new byte[BLOCO];
            for (int i = 0; i < BLOCO; i++) {
                bloco[i] = de + i < ate ? dados[de + i] : (byte) 0xFF;
            }
            comando(pedido(OP_FLASH_DATA,
                            juntar(u32(BLOCO), u32(seq), u32(0), u32(0), bloco),
                            checksum(bloco)),
                    OP_FLASH_DATA, 5000, "FLASH_DATA #" + seq);
            if (seq % 64 == 0 || seq == blocos - 1) {
                progresso.onProgresso(nome + ": gravando " + ate + " / " + tamanho + " bytes",
                        (int) ((seq + 1) * 100 / blocos));
            }
        }
        // Sem FLASH_END: no ROM ele sai do bootloader e roda o firmware;
        // quem chama faz o reset final.
    }

    public void verificar(byte[] dados, long offset, String nome) throws IOException {
        progresso.onProgresso(nome + ": conferindo MD5 na placa…", 99);
        Resposta r = comando(pedido(OP_SPI_FLASH_MD5,
                        juntar(u32(offset), u32(dados.length), u32(0), u32(0)), 0),
                OP_SPI_FLASH_MD5,
                Math.max(8000L, 8000L * (dados.length / 1048576 + 1)),
                "SPI_FLASH_MD5");
        String naPlaca = new String(r.payload, 0,
                Math.min(32, r.payload.length), "US-ASCII").toLowerCase();
        String esperado = md5Hex(dados);
        if (!naPlaca.equals(esperado)) {
            throw new Falha(nome + ": MD5 nao confere (placa " + naPlaca
                    + ", esperado " + esperado + "). Nao desligue; tente gravar de novo.");
        }
        progresso.onProgresso(nome + ": gravado e conferido (MD5 ok)", 100);
    }
}
