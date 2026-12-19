# YGG-ESP32 — firmware MicroPython para ESP32-S3 (MVP funcional).
# Copiar para a placa: main.py, engine.py, config.json
# Opcional: segredos.py (Wi-Fi/MQTT) — Wi-Fi vai pelo cartao Wi-Fi do app (OTG)
# Seguranca ainda simples (decisao do Rafael: funcionar primeiro):
# webhook local sem senha — usar so na rede de casa, nao expor na internet.
import json
import time

try:
    import machine
except ImportError:  # rodando fora da placa (teste de sintaxe)
    machine = None

from engine import Motor, validar_config

try:
    import segredos
except ImportError:
    segredos = None


def cfg_local(nome, padrao=""):
    return getattr(segredos, nome, padrao) if segredos else padrao


class HalEsp32(object):
    def __init__(self):
        self._pinos = {}
        self._pwms = {}
        self._adcs = {}
        self.mqtt = None

    def _pin(self, pino, modo=None, pull=None):
        chave = (pino, modo, pull)
        if chave not in self._pinos:
            if modo is None:
                self._pinos[chave] = machine.Pin(pino)
            elif pull is not None:
                self._pinos[chave] = machine.Pin(pino, modo, pull)
            else:
                self._pinos[chave] = machine.Pin(pino, modo)
        return self._pinos[chave]

    def gpio_read(self, pino):
        # Entrada com pull-up interno: botao entre o pino e GND le 0 apertado.
        # Pino ja configurado como saida mantem o valor escrito.
        for (p, modo, _pull), pin in self._pinos.items():
            if p == pino and modo == machine.Pin.OUT:
                return pin.value()
        return self._pin(pino, machine.Pin.IN, machine.Pin.PULL_UP).value()

    def gpio_write(self, pino, valor):
        self._pin(pino, machine.Pin.OUT).value(1 if valor else 0)

    def adc_read(self, pino):
        if pino not in self._adcs:
            adc = machine.ADC(machine.Pin(pino))
            try:
                adc.atten(machine.ADC.ATTN_11DB)  # faixa ~0-3.3V
            except Exception:
                pass
            self._adcs[pino] = adc
        return self._adcs[pino].read()

    def pwm_write(self, pino, duty, freq):
        if pino not in self._pwms:
            self._pwms[pino] = machine.PWM(machine.Pin(pino))
        pwm = self._pwms[pino]
        pwm.freq(max(1, freq))
        pwm.duty(max(0, min(1023, duty)))

    def log(self, texto):
        print("[ygg]", texto)

    def mqtt_publish(self, topico, mensagem):
        if self.mqtt is None:
            raise Exception("MQTT nao conectado")
        self.mqtt.publish(topico, mensagem)

    def http_request(self, metodo, url, corpo):
        import urequests
        if metodo.upper() == "POST":
            r = urequests.post(url, data=corpo)
        else:
            r = urequests.get(url)
        r.close()

    def restart(self):
        machine.reset()


def acertar_relogio(cfg):
    # Hora enviada pelo app Yggdrasil Esp32 (config.json > relogio.datetime).
    # Sem isso (e sem Wi-Fi/NTP) o gatilho de horario nao sabe que horas sao.
    rel = cfg.get("relogio") or {}
    dt = rel.get("datetime")
    if dt and len(dt) >= 7:
        try:
            # RTC datetime: (ano, mes, dia, dia_semana 0=seg, hora, min, seg, micros)
            machine.RTC().datetime((dt[0], dt[1], dt[2], dt[3], dt[4], dt[5], dt[6], 0))
            print("[ygg] relogio acertado pelo app: %02d:%02d" % (dt[4], dt[5]))
        except Exception as e:
            print("[ygg] nao acertou relogio:", e)


def conectar_wifi(cfg=None):
    ssid = cfg_local("WIFI_SSID")
    if not ssid:
        print("[ygg] sem Wi-Fi configurado (cartao Wi-Fi do app) — regras locais funcionam")
        return None
    import network
    wlan = network.WLAN(network.STA_IF)
    wlan.active(True)
    if not wlan.isconnected():
        wlan.connect(ssid, cfg_local("WIFI_SENHA"))
        for _ in range(100):
            if wlan.isconnected():
                break
            time.sleep_ms(100)
    if wlan.isconnected():
        print("[ygg] Wi-Fi ok, IP:", wlan.ifconfig()[0])
        try:
            import ntptime
            ntptime.settime()
            fuso = int(((cfg or {}).get("relogio") or {}).get("fuso_horas", -4))
            lt = time.localtime(time.time() + fuso * 3600)
            machine.RTC().datetime((lt[0], lt[1], lt[2], lt[6], lt[3], lt[4], lt[5], 0))
            print("[ygg] relogio sincronizado por NTP (fuso %d)" % fuso)
        except Exception as e:
            print("[ygg] sem sincronizar relogio:", e)
        return wlan
    print("[ygg] Wi-Fi nao conectou — seguindo sem rede")
    return None


def conectar_mqtt(hal, motor, cfg):
    servidor = cfg_local("MQTT_SERVIDOR")
    if not servidor:
        return None
    try:
        from umqtt.simple import MQTTClient
    except ImportError:
        print("[ygg] umqtt nao disponivel neste MicroPython")
        return None
    cliente_id = (cfg.get("dispositivo") or {}).get("id") or "ygg-esp32"
    cliente = MQTTClient(cliente_id, servidor,
                         port=int(cfg_local("MQTT_PORTA", 1883) or 1883),
                         user=cfg_local("MQTT_USUARIO") or None,
                         password=cfg_local("MQTT_SENHA") or None)
    cliente.set_callback(lambda t, m: motor.evento_mqtt(t.decode(), m.decode()))
    cliente.connect()
    for regra in cfg.get("regras") or []:
        g = regra.get("gatilho") or {}
        if g.get("tipo") == "mqtt" and g.get("topico"):
            cliente.subscribe(g["topico"])
            print("[ygg] MQTT ouvindo:", g["topico"])
    hal.mqtt = cliente
    return cliente


def abrir_webhook(motor):
    """Servidor HTTP simples: GET /hook/<nome> dispara gatilho webhook <nome>."""
    try:
        import socket
        servidor = socket.socket()
        servidor.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        servidor.bind(("0.0.0.0", 8080))
        servidor.listen(2)
        servidor.setblocking(False)
        print("[ygg] webhook em http://<ip-da-placa>:8080/hook/<nome>")
        return servidor
    except Exception as e:
        print("[ygg] webhook nao abriu:", e)
        return None


def checar_webhook(servidor, motor):
    if servidor is None:
        return
    try:
        conexao, _endereco = servidor.accept()
    except OSError:
        return  # ninguem chamou
    try:
        conexao.settimeout(1)
        pedido = conexao.recv(512).decode()
        primeira = pedido.split("\r\n")[0] if pedido else ""
        partes = primeira.split(" ")
        caminho = partes[1] if len(partes) > 1 else "/"
        if caminho.startswith("/hook/"):
            nome = caminho[6:].split("?")[0]
            motor.evento_webhook(nome)
            corpo = "ok: " + nome
        else:
            corpo = "YGG-ESP32: use /hook/<nome>"
        conexao.send("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\n\r\n" + corpo)
    except Exception as e:
        print("[ygg] erro no webhook:", e)
    finally:
        conexao.close()


def main():
    with open("config.json") as f:
        cfg = json.load(f)
    erros = validar_config(cfg)
    if erros:
        print("[ygg] config.json com erros, nada vai rodar:")
        for e in erros:
            print(" -", e)
        return
    hal = HalEsp32()
    motor = Motor(cfg, hal)
    nome = (cfg.get("dispositivo") or {}).get("nome") or "YGG-ESP32"
    print("[ygg] %s: %d regra(s) ativa(s)" % (nome, len(motor.regras)))

    acertar_relogio(cfg)
    wlan = conectar_wifi(cfg)
    mqtt = None
    webhook = None
    if wlan is not None:
        try:
            mqtt = conectar_mqtt(hal, motor, cfg)
        except Exception as e:
            print("[ygg] MQTT nao conectou:", e)
        webhook = abrir_webhook(motor)

    while True:
        try:
            if mqtt is not None:
                mqtt.check_msg()
        except Exception as e:
            print("[ygg] MQTT caiu:", e)
            mqtt = None
            hal.mqtt = None
        checar_webhook(webhook, motor)
        motor.tick(time.ticks_ms(), time.localtime())
        time.sleep_ms(20)


if __name__ == "__main__":
    main()
