# YGG-ESP32 — firmware MicroPython para ESP32-S3 (MVP funcional).
# Copiar para a placa: main.py, engine.py, config.json
# Opcional: segredos.py (Wi-Fi/MQTT) — Wi-Fi vai pelo cartao Wi-Fi do app (OTG)
# Seguranca ainda simples (decisao do Rafael: funcionar primeiro):
# servidor local sem senha (webhook, terminal/log, regras, descoberta UDP)
# — usar so na rede de casa, nao expor na internet. Token vem na fila de seguranca.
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


# ---------- terminal por Wi-Fi: buffer de log ----------
# Toda linha [ygg] fica guardada com numero de sequencia; o app busca
# GET /log?desde=N e mostra no console, igual ao terminal pelo cabo.
_log_seq = [0]
_log_linhas = []  # [(seq, texto)], ultimas 200


def registrar_log(texto):
    _log_seq[0] += 1
    _log_linhas.append((_log_seq[0], texto))
    if len(_log_linhas) > 200:
        _log_linhas.pop(0)
    print(texto)


def log_linha(*args):
    registrar_log(" ".join(str(a) for a in args))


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
        registrar_log("[ygg] " + texto)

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
            log_linha("[ygg] relogio acertado pelo app: %02d:%02d" % (dt[4], dt[5]))
        except Exception as e:
            log_linha("[ygg] nao acertou relogio:", e)


def conectar_wifi(cfg=None):
    ssid = cfg_local("WIFI_SSID")
    if not ssid:
        log_linha("[ygg] sem Wi-Fi configurado (cartao Wi-Fi do app) — regras locais funcionam")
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
        log_linha("[ygg] Wi-Fi ok, IP:", wlan.ifconfig()[0])
        try:
            import ntptime
            ntptime.settime()
            fuso = int(((cfg or {}).get("relogio") or {}).get("fuso_horas", -4))
            lt = time.localtime(time.time() + fuso * 3600)
            machine.RTC().datetime((lt[0], lt[1], lt[2], lt[6], lt[3], lt[4], lt[5], 0))
            log_linha("[ygg] relogio sincronizado por NTP (fuso %d)" % fuso)
        except Exception as e:
            log_linha("[ygg] sem sincronizar relogio:", e)
        return wlan
    log_linha("[ygg] Wi-Fi nao conectou — seguindo sem rede")
    return None


def conectar_mqtt(hal, motor, cfg):
    servidor = cfg_local("MQTT_SERVIDOR")
    if not servidor:
        return None
    try:
        from umqtt.simple import MQTTClient
    except ImportError:
        log_linha("[ygg] umqtt nao disponivel neste MicroPython")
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
            log_linha("[ygg] MQTT ouvindo:", g["topico"])
    hal.mqtt = cliente
    return cliente


# ---------- servidor local por Wi-Fi (terminal, regras, webhook) ----------
# Porta 8080, so rede de casa, sem senha por enquanto (funcional primeiro):
#   GET  /ping            -> {"app":"ygg-esp32","nome":...,"ip":...,"regras":N}
#   GET  /log?desde=N     -> linhas do terminal depois da sequencia N
#   GET  /config          -> config.json atual
#   POST /config          -> grava regras novas (valida antes) e reinicia
#   POST /reiniciar       -> reinicia a placa
#   GET  /hook/<nome>     -> dispara gatilho webhook <nome>
# Descoberta: UDP 8266, app manda "YGG-ESP32?" e a placa responde nome+IP.
CONFIG_PATH = "config.json"
PORTA_HTTP = 8080
PORTA_DESCOBERTA = 8266
_estado = {"reiniciar_ms": None}


def _agora_ms():
    try:
        return time.ticks_ms()
    except AttributeError:  # CPython (testes)
        return int(time.time() * 1000)


def _agendar_reinicio(ms=600):
    try:
        _estado["reiniciar_ms"] = time.ticks_add(time.ticks_ms(), ms)
    except AttributeError:
        _estado["reiniciar_ms"] = _agora_ms() + ms


def _nome_placa(cfg):
    return (cfg.get("dispositivo") or {}).get("nome") or "YGG-ESP32"


def resposta_descoberta(nome, ip):
    return "YGG-ESP32|%s|%s" % (nome, ip)


def processar_pedido(metodo, caminho, corpo, motor, cfg, ip):
    """Rota pura do servidor local: retorna (codigo, corpo, tipo)."""
    rota, _, consulta = caminho.partition("?")
    if rota == "/ping":
        return 200, json.dumps({"app": "ygg-esp32", "nome": _nome_placa(cfg),
                                "ip": ip, "regras": len(motor.regras)}), "application/json"
    if rota == "/log":
        desde = 0
        for parte in consulta.split("&"):
            if parte.startswith("desde="):
                try:
                    desde = int(parte[6:])
                except ValueError:
                    desde = 0
        linhas = [[seq, texto] for seq, texto in _log_linhas if seq > desde]
        return 200, json.dumps({"linhas": linhas, "ultimo": _log_seq[0]}), "application/json"
    if rota == "/config" and metodo == "GET":
        try:
            with open(CONFIG_PATH) as f:
                return 200, f.read(), "application/json"
        except Exception as e:
            return 404, "sem config: %s" % e, "text/plain; charset=utf-8"
    if rota == "/config" and metodo == "POST":
        try:
            novo = json.loads(corpo)
        except Exception as e:
            return 400, json.dumps({"ok": False, "erros": ["JSON invalido: %s" % e]}), "application/json"
        erros = validar_config(novo)
        if erros:
            return 400, json.dumps({"ok": False, "erros": erros}), "application/json"
        with open(CONFIG_PATH, "w") as f:
            f.write(json.dumps(novo))
        log_linha("[ygg] regras novas recebidas por Wi-Fi (%d regra(s)) — reiniciando"
                  % len(novo.get("regras") or []))
        _agendar_reinicio()
        return 200, json.dumps({"ok": True, "regras": len(novo.get("regras") or [])}), "application/json"
    if rota == "/reiniciar" and metodo == "POST":
        log_linha("[ygg] reinicio pedido por Wi-Fi")
        _agendar_reinicio()
        return 200, json.dumps({"ok": True}), "application/json"
    if rota.startswith("/hook/"):
        nome = rota[6:]
        motor.evento_webhook(nome)
        return 200, "ok: " + nome, "text/plain; charset=utf-8"
    return 404, ("YGG-ESP32: /ping /log /config /reiniciar /hook/<nome>"), "text/plain; charset=utf-8"


def abrir_servidor():
    try:
        import socket
        servidor = socket.socket()
        servidor.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        servidor.bind(("0.0.0.0", PORTA_HTTP))
        servidor.listen(2)
        servidor.setblocking(False)
        log_linha("[ygg] terminal/regras por Wi-Fi em http://<ip-da-placa>:%d" % PORTA_HTTP)
        return servidor
    except Exception as e:
        log_linha("[ygg] servidor local nao abriu:", e)
        return None


def abrir_descoberta():
    try:
        import socket
        udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        udp.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        udp.bind(("0.0.0.0", PORTA_DESCOBERTA))
        udp.setblocking(False)
        return udp
    except Exception as e:
        log_linha("[ygg] descoberta UDP nao abriu:", e)
        return None


def checar_descoberta(udp, cfg, ip):
    if udp is None:
        return
    try:
        dados, endereco = udp.recvfrom(128)
    except OSError:
        return
    try:
        if dados.decode().strip().startswith("YGG-ESP32?"):
            udp.sendto(resposta_descoberta(_nome_placa(cfg), ip).encode(), endereco)
    except Exception as e:
        log_linha("[ygg] erro na descoberta:", e)


def _ler_pedido(conexao):
    dados = b""
    while b"\r\n\r\n" not in dados and len(dados) < 8192:
        parte = conexao.recv(1024)
        if not parte:
            break
        dados += parte
    cabecalho, _, corpo = dados.partition(b"\r\n\r\n")
    linhas = cabecalho.decode().split("\r\n")
    metodo, caminho = "GET", "/"
    if linhas and linhas[0]:
        partes = linhas[0].split(" ")
        if len(partes) >= 2:
            metodo, caminho = partes[0], partes[1]
    tamanho = 0
    for linha in linhas[1:]:
        if linha.lower().startswith("content-length:"):
            try:
                tamanho = int(linha.split(":", 1)[1].strip())
            except ValueError:
                tamanho = 0
    tamanho = min(tamanho, 65536)
    while len(corpo) < tamanho:
        parte = conexao.recv(min(4096, tamanho - len(corpo)))
        if not parte:
            break
        corpo += parte
    return metodo, caminho, corpo[:tamanho].decode()


def checar_servidor(servidor, motor, cfg, ip):
    if servidor is None:
        return
    try:
        conexao, _endereco = servidor.accept()
    except OSError:
        return  # ninguem chamou
    try:
        conexao.settimeout(3)
        metodo, caminho, corpo = _ler_pedido(conexao)
        codigo, resposta, tipo = processar_pedido(metodo, caminho, corpo, motor, cfg, ip)
        conexao.send(("HTTP/1.1 %d OK\r\nContent-Type: %s\r\n"
                      "Content-Length: %d\r\nConnection: close\r\n\r\n"
                      % (codigo, tipo, len(resposta.encode()))).encode()
                     + resposta.encode())
    except Exception as e:
        log_linha("[ygg] erro no servidor local:", e)
    finally:
        conexao.close()


def main():
    with open("config.json") as f:
        cfg = json.load(f)
    erros = validar_config(cfg)
    if erros:
        log_linha("[ygg] config.json com erros, nada vai rodar:")
        for e in erros:
            print(" -", e)
        return
    hal = HalEsp32()
    motor = Motor(cfg, hal)
    nome = (cfg.get("dispositivo") or {}).get("nome") or "YGG-ESP32"
    log_linha("[ygg] %s: %d regra(s) ativa(s)" % (nome, len(motor.regras)))

    acertar_relogio(cfg)
    wlan = conectar_wifi(cfg)
    mqtt = None
    servidor = None
    descoberta = None
    ip = ""
    if wlan is not None:
        ip = wlan.ifconfig()[0]
        try:
            mqtt = conectar_mqtt(hal, motor, cfg)
        except Exception as e:
            log_linha("[ygg] MQTT nao conectou:", e)
        servidor = abrir_servidor()
        descoberta = abrir_descoberta()

    while True:
        try:
            if mqtt is not None:
                mqtt.check_msg()
        except Exception as e:
            log_linha("[ygg] MQTT caiu:", e)
            mqtt = None
            hal.mqtt = None
        checar_servidor(servidor, motor, cfg, ip)
        checar_descoberta(descoberta, cfg, ip)
        if _estado["reiniciar_ms"] is not None and \
                time.ticks_diff(time.ticks_ms(), _estado["reiniciar_ms"]) >= 0:
            log_linha("[ygg] reiniciando…")
            machine.reset()
        motor.tick(time.ticks_ms(), time.localtime())
        time.sleep_ms(20)


if __name__ == "__main__":
    main()
