package br.yggdrasil.esp32;

import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Serial USB host (OTG) minimo para ESP32-S3 e placas ESP32 comuns.
 * Suporta: CDC-ACM (USB nativo do ESP32-S3, VID 0x303A),
 * CP210x (0x10C4) e CH340/CH341 (0x1A86). Sequencias de inicializacao
 * CP210x/CH34x conforme a biblioteca usb-serial-for-android (MIT).
 */
public class UsbSerial {
    public interface Listener {
        void onDados(String texto);
        void onErro(String mensagem);
    }

    private final UsbManager manager;
    private final Listener listener;
    private UsbDevice device;
    private UsbDeviceConnection conn;
    private UsbEndpoint epIn;
    private UsbEndpoint epOut;
    private Thread leitor;
    private volatile boolean aberto = false;
    private String tipo = "";
    private final StringBuilder rx = new StringBuilder();
    private int rxMarca = 0;

    public UsbSerial(UsbManager manager, Listener listener) {
        this.manager = manager;
        this.listener = listener;
    }

    public boolean isAberto() { return aberto; }
    public String getTipo() { return tipo; }
    public UsbDevice getDevice() { return device; }

    public static boolean ehConhecido(UsbDevice d) {
        int vid = d.getVendorId();
        if (vid == 0x303A || vid == 0x10C4 || vid == 0x1A86 || vid == 0x0403) return true;
        for (int i = 0; i < d.getInterfaceCount(); i++) {
            if (d.getInterface(i).getInterfaceClass() == UsbConstants.USB_CLASS_CDC_DATA) return true;
        }
        return false;
    }

    public synchronized void abrir(UsbDevice d) throws IOException {
        fechar();
        device = d;
        conn = manager.openDevice(d);
        if (conn == null) throw new IOException("Nao consegui abrir o dispositivo USB (permissao?)");

        UsbInterface ifaceDados = null;
        UsbInterface ifaceControle = null;
        for (int i = 0; i < d.getInterfaceCount(); i++) {
            UsbInterface itf = d.getInterface(i);
            if (itf.getInterfaceClass() == UsbConstants.USB_CLASS_CDC_DATA) ifaceDados = itf;
            if (itf.getInterfaceClass() == UsbConstants.USB_CLASS_COMM) ifaceControle = itf;
        }
        if (ifaceDados == null) {
            // CP210x / CH340: interface unica (ou primeira com endpoints bulk)
            for (int i = 0; i < d.getInterfaceCount() && ifaceDados == null; i++) {
                UsbInterface itf = d.getInterface(i);
                for (int e = 0; e < itf.getEndpointCount(); e++) {
                    if (itf.getEndpoint(e).getType() == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                        ifaceDados = itf;
                        break;
                    }
                }
            }
        }
        if (ifaceDados == null) throw new IOException("Dispositivo sem interface serial (bulk)");

        if (ifaceControle != null && ifaceControle != ifaceDados) {
            conn.claimInterface(ifaceControle, true);
        }
        if (!conn.claimInterface(ifaceDados, true)) {
            throw new IOException("Nao consegui reservar a interface serial");
        }
        for (int e = 0; e < ifaceDados.getEndpointCount(); e++) {
            UsbEndpoint ep = ifaceDados.getEndpoint(e);
            if (ep.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) continue;
            if (ep.getDirection() == UsbConstants.USB_DIR_IN) epIn = ep;
            else epOut = ep;
        }
        if (epIn == null || epOut == null) throw new IOException("Endpoints serial nao encontrados");

        int vid = d.getVendorId();
        if (vid == 0x10C4) { tipo = "CP210x"; initCp210x(); }
        else if (vid == 0x1A86) { tipo = "CH340"; initCh340(); }
        else { tipo = "CDC-ACM (USB nativo)"; initCdc(ifaceControle != null ? ifaceControle.getId() : 0); }

        aberto = true;
        leitor = new Thread(this::loopLeitura, "ygg-usb-leitor");
        leitor.setDaemon(true);
        leitor.start();
    }

    private void initCdc(int ifaceId) {
        // SET_LINE_CODING 115200 8N1
        byte[] lc = new byte[7];
        int baud = 115200;
        lc[0] = (byte) (baud & 0xFF);
        lc[1] = (byte) ((baud >> 8) & 0xFF);
        lc[2] = (byte) ((baud >> 16) & 0xFF);
        lc[3] = (byte) ((baud >> 24) & 0xFF);
        lc[4] = 0; // 1 stop bit
        lc[5] = 0; // sem paridade
        lc[6] = 8; // 8 bits
        conn.controlTransfer(0x21, 0x20, 0, ifaceId, lc, lc.length, 1000);
        // SET_CONTROL_LINE_STATE: DTR=1, RTS=0 (nao resetar a placa)
        conn.controlTransfer(0x21, 0x22, 0x01, ifaceId, null, 0, 1000);
    }

    private int cpConfig(int request, int value, byte[] data) {
        return conn.controlTransfer(0x41, request, value, 0, data, data == null ? 0 : data.length, 1000);
    }

    private void initCp210x() throws IOException {
        if (cpConfig(0x00, 0x0001, null) < 0) throw new IOException("CP210x: falha ao habilitar UART");
        byte[] baud = new byte[4];
        int b = 115200;
        baud[0] = (byte) (b & 0xFF);
        baud[1] = (byte) ((b >> 8) & 0xFF);
        baud[2] = (byte) ((b >> 16) & 0xFF);
        baud[3] = (byte) ((b >> 24) & 0xFF);
        cpConfig(0x1E, 0, baud);          // SET_BAUDRATE
        cpConfig(0x03, 0x0800, null);     // SET_LINE_CTL: 8 bits, sem paridade, 1 stop
        cpConfig(0x07, 0x101 | 0x200, null); // SET_MHS: DTR ligado, RTS desligado
    }

    private int chOut(int request, int value, int index) {
        return conn.controlTransfer(0x40, request, value, index, null, 0, 1000);
    }

    private int chIn(int request, int value, byte[] buffer) {
        return conn.controlTransfer(0xC0, request, value, 0, buffer, buffer.length, 1000);
    }

    private void chBaud(int baudRate) throws IOException {
        long factor = 1532620800L / baudRate;
        long divisor = 3;
        while (factor > 0xfff0 && divisor > 0) {
            factor >>= 3;
            divisor--;
        }
        factor = 0x10000 - factor;
        divisor |= 0x0080;
        int val1 = (int) ((factor & 0xff00) | divisor);
        int val2 = (int) (factor & 0xff);
        if (chOut(0x9A, 0x1312, val1) < 0 || chOut(0x9A, 0x0F2C, val2) < 0) {
            throw new IOException("CH340: falha ao definir baud rate");
        }
    }

    private void initCh340() throws IOException {
        byte[] buf = new byte[2];
        chIn(0x5F, 0, buf);
        if (chOut(0xA1, 0, 0) < 0) throw new IOException("CH340: init falhou");
        chBaud(9600);
        chIn(0x95, 0x2518, buf);
        // LCR: RX+TX habilitados, 8 bits
        if (chOut(0x9A, 0x2518, 0x80 | 0x40 | 0x03) < 0) throw new IOException("CH340: LCR falhou");
        chIn(0x95, 0x0706, buf);
        if (chOut(0xA1, 0x501F, 0xD90A) < 0) throw new IOException("CH340: init 2 falhou");
        chBaud(115200);
        // DTR ligado, RTS desligado (SCL_DTR=0x20, SCL_RTS=0x40, valor invertido)
        chOut(0xA4, ~(0x20), 0);
        chIn(0x95, 0x0706, buf);
    }

    private void loopLeitura() {
        byte[] buffer = new byte[4096];
        while (aberto) {
            int n;
            try {
                n = conn.bulkTransfer(epIn, buffer, buffer.length, 500);
            } catch (Exception e) {
                if (aberto) listener.onErro("Leitura USB falhou: " + e.getMessage());
                break;
            }
            if (n > 0) {
                String texto = new String(buffer, 0, n, StandardCharsets.UTF_8);
                synchronized (rx) {
                    rx.append(texto);
                    if (rx.length() > 200000) {
                        rx.delete(0, rx.length() - 100000);
                        rxMarca = Math.max(0, rxMarca - 100000);
                    }
                    rx.notifyAll();
                }
                listener.onDados(texto);
            } else if (n < 0 && aberto) {
                // timeout comum no Android retorna -1; so pausa um pouco
                try { Thread.sleep(30); } catch (InterruptedException ignored) { }
            }
        }
    }

    public synchronized void escrever(byte[] dados) throws IOException {
        if (!aberto) throw new IOException("Nao conectado");
        int enviado = 0;
        while (enviado < dados.length) {
            int bloco = Math.min(4096, dados.length - enviado);
            byte[] parte = new byte[bloco];
            System.arraycopy(dados, enviado, parte, 0, bloco);
            int n = conn.bulkTransfer(epOut, parte, bloco, 5000);
            if (n < 0) throw new IOException("Falha ao enviar pela USB");
            enviado += n;
        }
    }

    public void escrever(String texto) throws IOException {
        escrever(texto.getBytes(StandardCharsets.UTF_8));
    }

    /** Marca a posicao atual do recebimento; esperarPor procura depois da marca. */
    public void marcarRx() {
        synchronized (rx) { rxMarca = rx.length(); }
    }

    public boolean esperarPor(String padrao, long timeoutMs) {
        long fim = System.currentTimeMillis() + timeoutMs;
        synchronized (rx) {
            while (System.currentTimeMillis() < fim) {
                int idx = rx.indexOf(padrao, rxMarca);
                if (idx >= 0) {
                    rxMarca = idx + padrao.length();
                    return true;
                }
                try { rx.wait(100); } catch (InterruptedException e) { return false; }
            }
            return rx.indexOf(padrao, rxMarca) >= 0;
        }
    }

    /** Apaga o buffer recebido (usado apos gravar segredo, para nao restar copia). */
    public void limparRx() {
        synchronized (rx) { rx.setLength(0); rxMarca = 0; }
    }

    public String rxDesdeMarca() {
        synchronized (rx) {
            return rx.substring(Math.min(rxMarca, rx.length()));
        }
    }

    public synchronized void fechar() {
        aberto = false;
        if (leitor != null) {
            try { leitor.join(700); } catch (InterruptedException ignored) { }
            leitor = null;
        }
        if (conn != null) {
            try { conn.close(); } catch (Exception ignored) { }
            conn = null;
        }
        device = null;
        epIn = null;
        epOut = null;
    }
}
