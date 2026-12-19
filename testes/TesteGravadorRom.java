import br.yggdrasil.esp32.EspRomFlasher;

import java.io.ByteArrayOutputStream;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.zip.Inflater;

/** ROM simulada: testa o protocolo do gravador sem placa de verdade. */
public class TesteGravadorRom {
    static class RomFalsa implements EspRomFlasher.Link {
        long magic = 0x9L; // ESP32-S3
        long jedecId = 0x001840EF; // expoente 0x18 = 16 MB
        byte[] flash = new byte[1024 * 1024];
        ByteArrayOutputStream comprimido = new ByteArrayOutputStream();
        long apagarBytes = 0;
        private final ArrayDeque<Byte> entrada = new ArrayDeque<>();
        private final ArrayDeque<Byte> saida = new ArrayDeque<>();

        RomFalsa() { Arrays.fill(flash, (byte) 0xFF); }

        @Override public void write(byte[] bytes) {
            for (byte b : bytes) entrada.add(b);
            processar();
        }

        @Override public byte[] readSome(long timeoutMs) {
            byte[] out = new byte[saida.size()];
            for (int i = 0; i < out.length; i++) out[i] = saida.removeFirst();
            return out;
        }

        private void processar() {
            // Extrai frames SLIP completos da entrada.
            java.util.List<Byte> frame = new java.util.ArrayList<>();
            boolean emFrame = false;
            boolean esc = false;
            java.util.List<byte[]> pacotes = new java.util.ArrayList<>();
            while (!entrada.isEmpty()) {
                int v = entrada.removeFirst() & 0xFF;
                if (v == 0xC0) {
                    if (emFrame && !frame.isEmpty()) {
                        byte[] p = new byte[frame.size()];
                        for (int i = 0; i < p.length; i++) p[i] = frame.get(i);
                        pacotes.add(p);
                    }
                    frame.clear();
                    emFrame = true;
                    esc = false;
                } else if (esc) {
                    esc = false;
                    frame.add((byte) (v == 0xDC ? 0xC0 : 0xDB));
                } else if (v == 0xDB) {
                    esc = true;
                } else if (emFrame) {
                    frame.add((byte) v);
                }
            }
            for (byte[] p : pacotes) responder(p);
        }

        private static long u32(byte[] b, int at) {
            long v = 0;
            for (int i = 0; i < 4; i++) v |= (long) (b[at + i] & 0xFF) << (8 * i);
            return v;
        }

        private void responder(byte[] p) {
            int op = p[1] & 0xFF;
            long valor = 0;
            byte[] payload = new byte[0];
            switch (op) {
                case 0x08: break; // SYNC
                case 0x0A: { // READ_REG
                    long end = u32(p, 8);
                    valor = end == 0x40001000L ? magic
                            : end == 0x60002058L ? jedecId : 0;
                    break;
                }
                case 0x09: break; // WRITE_REG
                case 0x0D: break; // SPI_ATTACH
                case 0x0B: break; // SPI_SET_PARAMS
                case 0x10: // FLASH_DEFL_BEGIN
                    apagarBytes = u32(p, 8);
                    comprimido.reset();
                    break;
                case 0x11: { // FLASH_DEFL_DATA
                    int tam = (int) u32(p, 8);
                    comprimido.write(p, 24, tam);
                    break;
                }
                case 0x13: { // SPI_FLASH_MD5
                    gravarDescomprimido();
                    int tam = (int) u32(p, 12);
                    try {
                        byte[] md5 = MessageDigest.getInstance("MD5")
                                .digest(Arrays.copyOf(flash, tam));
                        StringBuilder sb = new StringBuilder();
                        for (byte b : md5) sb.append(String.format("%02x", b));
                        payload = sb.toString().getBytes("US-ASCII");
                    } catch (Exception e) { throw new RuntimeException(e); }
                    break;
                }
                default: break;
            }
            byte[] resp = new byte[8 + payload.length + 4];
            resp[0] = 0x01;
            resp[1] = (byte) op;
            int tam = payload.length + 4;
            resp[2] = (byte) (tam & 0xFF);
            resp[3] = (byte) ((tam >> 8) & 0xFF);
            for (int i = 0; i < 4; i++) resp[4 + i] = (byte) ((valor >> (8 * i)) & 0xFF);
            System.arraycopy(payload, 0, resp, 8, payload.length);
            // status 4 bytes zerados = ok
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write(0xC0);
            for (byte b : resp) {
                int v = b & 0xFF;
                if (v == 0xC0) { out.write(0xDB); out.write(0xDC); }
                else if (v == 0xDB) { out.write(0xDB); out.write(0xDD); }
                else out.write(v);
            }
            out.write(0xC0);
            for (byte b : out.toByteArray()) saida.add(b);
        }

        private void gravarDescomprimido() {
            try {
                Inflater inf = new Inflater();
                inf.setInput(comprimido.toByteArray());
                byte[] buf = new byte[16384];
                int pos = 0;
                while (!inf.finished() && pos < flash.length) {
                    int n = inf.inflate(buf);
                    if (n == 0) break;
                    System.arraycopy(buf, 0, flash, pos, Math.min(n, flash.length - pos));
                    pos += n;
                }
                inf.end();
            } catch (Exception e) { throw new RuntimeException(e); }
        }
    }

    private static void afirmar(boolean cond, String nome) {
        if (!cond) throw new AssertionError("FALHOU: " + nome);
        System.out.println("ok - " + nome);
    }

    public static void main(String[] args) throws Exception {
        RomFalsa rom = new RomFalsa();
        EspRomFlasher g = new EspRomFlasher(rom, null);
        g.sync(3);
        afirmar("ESP32-S3".equals(g.detectarEsp32s3()), "detecta ESP32-S3 pelo magic");
        g.desligarWatchdogs();
        g.spiAttach();
        afirmar(g.detectarFlashBytes() == 16L * 1024 * 1024,
                "detecta flash de 16 MB pelo JEDEC ID");
        g.spiSetParams(1024 * 1024);

        byte[] imagem = new byte[100000];
        for (int i = 0; i < imagem.length; i++) imagem[i] = (byte) (i * 31);
        imagem[0] = (byte) 0xE9;
        g.gravarApagandoTudo(imagem, 1024 * 1024, "teste");
        afirmar(rom.apagarBytes == 1024 * 1024, "apaga a flash inteira");
        afirmar(Arrays.equals(Arrays.copyOf(rom.flash, imagem.length), imagem),
                "imagem gravada confere byte a byte");
        afirmar(rom.flash[imagem.length] == (byte) 0xFF
                && rom.flash[rom.flash.length - 1] == (byte) 0xFF,
                "resto da flash apagado (0xFF)");

        RomFalsa romErrada = new RomFalsa();
        romErrada.magic = 0x00F01D83L; // ESP32 classico
        EspRomFlasher g2 = new EspRomFlasher(romErrada, null);
        g2.sync(3);
        boolean recusou = false;
        try {
            g2.detectarEsp32s3();
        } catch (EspRomFlasher.Falha e) {
            recusou = e.getMessage().contains("ESP32");
        }
        afirmar(recusou, "recusa chip que nao e ESP32-S3 antes de apagar");
        System.out.println("TODOS OK");
    }
}
