# Motor de regras YGG-ESP32 (MicroPython e CPython, sem dependencias).
# Uma regra = gatilho -> condicoes -> acoes, estilo MacroDroid.
# O motor nao conhece o hardware: quem chama fornece um "hal" com:
#   gpio_read(pin) -> 0/1 ; gpio_write(pin, valor) ; adc_read(pin) -> int
#   pwm_write(pin, duty_0_1023, freq) ; log(texto)
#   mqtt_publish(topico, mensagem) ; http_request(metodo, url, corpo)
#   restart()
# Metodos opcionais do hal podem faltar: a acao vira registro de erro, nao trava.

SCHEMA = "ygg-esp32/1"

GATILHOS = ("boot", "intervalo", "horario", "gpio", "analogico",
            "mqtt", "webhook", "manual")
CONDICOES = ("sempre", "gpio_estado", "variavel", "analogico", "horario_entre")
ACOES = ("gpio_ligar", "gpio_desligar", "gpio_alternar", "gpio_pulso",
         "pwm", "esperar", "variavel_definir", "variavel_somar",
         "mqtt_publicar", "http", "registrar", "reiniciar")


def _num(v, padrao=0):
    try:
        return float(v)
    except Exception:
        return padrao


def _inteiro_se_der(v):
    return int(v) if v == int(v) else v


def _comparar(valor, op, alvo):
    if op == ">":
        return valor > alvo
    if op == ">=":
        return valor >= alvo
    if op == "<":
        return valor < alvo
    if op == "<=":
        return valor <= alvo
    if op == "!=":
        return valor != alvo
    return valor == alvo  # "==" e qualquer outro


def validar_config(cfg):
    """Retorna lista de erros (vazia = valida). Nunca levanta excecao."""
    erros = []
    if not isinstance(cfg, dict):
        return ["config nao e um objeto JSON"]
    if cfg.get("schema") != SCHEMA:
        erros.append("schema deve ser '%s'" % SCHEMA)
    regras = cfg.get("regras")
    if not isinstance(regras, list):
        return erros + ["'regras' deve ser uma lista"]
    ids = {}
    for i, r in enumerate(regras):
        onde = "regra %d" % (i + 1)
        if not isinstance(r, dict):
            erros.append(onde + ": nao e objeto")
            continue
        rid = r.get("id")
        if not rid:
            erros.append(onde + ": sem id")
        elif rid in ids:
            erros.append(onde + ": id repetido '%s'" % rid)
        ids[rid] = True
        if not r.get("nome"):
            erros.append(onde + ": sem nome")
        g = r.get("gatilho") or {}
        if g.get("tipo") not in GATILHOS:
            erros.append(onde + ": gatilho invalido '%s'" % g.get("tipo"))
        if g.get("tipo") == "intervalo" and _num(g.get("segundos")) <= 0:
            erros.append(onde + ": intervalo precisa de segundos > 0")
        if g.get("tipo") in ("gpio", "analogico") and g.get("pino") is None:
            erros.append(onde + ": gatilho precisa de pino")
        if g.get("tipo") == "mqtt" and not g.get("topico"):
            erros.append(onde + ": gatilho mqtt precisa de topico")
        if g.get("tipo") in ("webhook", "manual") and not g.get("nome"):
            erros.append(onde + ": gatilho precisa de nome")
        for c in r.get("condicoes") or []:
            if (c or {}).get("tipo") not in CONDICOES:
                erros.append(onde + ": condicao invalida '%s'" % (c or {}).get("tipo"))
        acoes = r.get("acoes")
        if not isinstance(acoes, list) or not acoes:
            erros.append(onde + ": precisa de pelo menos 1 acao")
            continue
        for a in acoes:
            if (a or {}).get("tipo") not in ACOES:
                erros.append(onde + ": acao invalida '%s'" % (a or {}).get("tipo"))
    return erros


class Motor(object):
    def __init__(self, cfg, hal):
        self.cfg = cfg or {}
        self.hal = hal
        self.variaveis = dict(self.cfg.get("variaveis") or {})
        self.regras = [r for r in (self.cfg.get("regras") or []) if r.get("ativo", True)]
        self._boot_feito = False
        self._ultimo_intervalo = {}   # id -> ms da ultima execucao
        self._gpio_anterior = {}      # id -> ultimo valor lido
        self._analog_anterior = {}    # id -> bool da comparacao anterior
        self._horario_feito = {}      # id -> chave "dia HH:MM" ja executada
        self._fila_eventos = []       # (tipo, nome_ou_topico, mensagem)
        self._trabalhos = []          # acoes em andamento (esperar/pulso)
        self._saidas = {}             # ultimo valor escrito em cada pino
        self.ultimo_log = []

    # ---------- entrada de eventos externos ----------
    def evento_mqtt(self, topico, mensagem):
        self._fila_eventos.append(("mqtt", topico, mensagem))

    def evento_webhook(self, nome):
        self._fila_eventos.append(("webhook", nome, ""))

    def evento_manual(self, nome):
        self._fila_eventos.append(("manual", nome, ""))

    # ---------- relogio ----------
    def tick(self, agora_ms, relogio=None):
        """Chamar em loop. relogio = tupla localtime (ano,mes,dia,hora,min,seg,...) ou None."""
        self._relogio_atual = relogio
        self._rodar_trabalhos(agora_ms)
        eventos, self._fila_eventos = self._fila_eventos, []
        for regra in self.regras:
            try:
                if self._gatilho_disparou(regra, agora_ms, relogio, eventos):
                    self._executar(regra, agora_ms)
            except Exception as e:  # regra quebrada nao derruba o motor
                self._log("erro na regra '%s': %s" % (regra.get("nome"), e))
        if not self._boot_feito:
            self._boot_feito = True

    def _gatilho_disparou(self, regra, agora_ms, relogio, eventos):
        g = regra.get("gatilho") or {}
        tipo = g.get("tipo")
        rid = regra.get("id")
        if tipo == "boot":
            return not self._boot_feito
        if tipo == "intervalo":
            periodo = int(_num(g.get("segundos")) * 1000)
            ultimo = self._ultimo_intervalo.get(rid)
            if ultimo is None:
                self._ultimo_intervalo[rid] = agora_ms
                return bool(g.get("ao_ligar"))
            if agora_ms - ultimo >= periodo:
                self._ultimo_intervalo[rid] = agora_ms
                return True
            return False
        if tipo == "horario":
            if not relogio:
                return False
            alvo = g.get("hora") or ""
            atual = "%02d:%02d" % (relogio[3], relogio[4])
            if atual != alvo:
                return False
            dias = g.get("dias")  # lista 0=seg..6=dom (localtime[6]); vazio = todo dia
            if dias and relogio[6] not in dias:
                return False
            chave = "%04d-%02d-%02d %s" % (relogio[0], relogio[1], relogio[2], atual)
            if self._horario_feito.get(rid) == chave:
                return False
            self._horario_feito[rid] = chave
            return True
        if tipo == "gpio":
            valor = 1 if self.hal.gpio_read(int(g["pino"])) else 0
            anterior = self._gpio_anterior.get(rid)
            self._gpio_anterior[rid] = valor
            if anterior is None or anterior == valor:
                return False
            borda = g.get("borda") or "subida"
            if borda == "subida":
                return anterior == 0 and valor == 1
            if borda == "descida":
                return anterior == 1 and valor == 0
            return True  # "mudanca"
        if tipo == "analogico":
            valor = self.hal.adc_read(int(g["pino"]))
            self.variaveis["sensor_%s" % g["pino"]] = valor
            agora = _comparar(valor, g.get("op") or ">", _num(g.get("valor")))
            anterior = self._analog_anterior.get(rid, False)
            self._analog_anterior[rid] = agora
            return agora and not anterior  # so ao cruzar, nao repete
        if tipo in ("mqtt", "webhook", "manual"):
            for ev_tipo, ev_nome, ev_msg in eventos:
                if ev_tipo != tipo:
                    continue
                if tipo == "mqtt":
                    if ev_nome != g.get("topico"):
                        continue
                    contem = g.get("contem")
                    if contem and contem not in ev_msg:
                        continue
                    return True
                if ev_nome == g.get("nome"):
                    return True
            return False
        return False

    # ---------- condicoes ----------
    def _condicoes_ok(self, regra, relogio=None):
        for c in regra.get("condicoes") or []:
            tipo = c.get("tipo")
            if tipo == "sempre":
                continue
            if tipo == "gpio_estado":
                if (1 if self.hal.gpio_read(int(c["pino"])) else 0) != int(_num(c.get("valor", 1))):
                    return False
            elif tipo == "variavel":
                atual = _num(self.variaveis.get(c.get("nome"), 0))
                if not _comparar(atual, c.get("op") or "==", _num(c.get("valor"))):
                    return False
            elif tipo == "analogico":
                atual = self.hal.adc_read(int(c["pino"]))
                self.variaveis["sensor_%s" % c["pino"]] = atual
                if not _comparar(atual, c.get("op") or ">", _num(c.get("valor"))):
                    return False
            elif tipo == "horario_entre":
                if not relogio:
                    return False
                atual = "%02d:%02d" % (relogio[3], relogio[4])
                ini, fim = c.get("inicio") or "00:00", c.get("fim") or "23:59"
                if ini <= fim:
                    if not (ini <= atual <= fim):
                        return False
                elif not (atual >= ini or atual <= fim):  # atravessa meia-noite
                    return False
        return True

    # ---------- acoes ----------
    def _executar(self, regra, agora_ms):
        if not self._condicoes_ok(regra, getattr(self, "_relogio_atual", None)):
            self._log("regra '%s': condicao nao passou" % regra.get("nome"))
            return
        self._log("regra '%s' executou" % regra.get("nome"))
        trabalho = {"regra": regra, "indice": 0, "acordar_ms": agora_ms}
        self._trabalhos.append(trabalho)
        self._rodar_trabalhos(agora_ms)

    def _rodar_trabalhos(self, agora_ms):
        restantes = []
        for t in self._trabalhos:
            if agora_ms < t["acordar_ms"]:
                restantes.append(t)
                continue
            acoes = t["regra"].get("acoes") or []
            while t["indice"] < len(acoes):
                acao = acoes[t["indice"]]
                t["indice"] += 1
                espera = self._acao(acao, agora_ms)
                if espera:  # esperar/pulso: pausa esta regra, outras continuam
                    t["acordar_ms"] = agora_ms + espera
                    restantes.append(t)
                    break
        self._trabalhos = restantes

    def _acao(self, a, agora_ms):
        """Executa uma acao; retorna ms de espera ou 0."""
        tipo = a.get("tipo")
        try:
            if tipo == "gpio_ligar":
                self._escrever(int(a["pino"]), 1)
            elif tipo == "gpio_desligar":
                self._escrever(int(a["pino"]), 0)
            elif tipo == "gpio_alternar":
                pino = int(a["pino"])
                self._escrever(pino, 0 if self._saidas.get(pino, 0) else 1)
            elif tipo == "gpio_pulso":
                pino = int(a["pino"])
                self._escrever(pino, int(_num(a.get("valor", 1))))
                # agenda desligar (ou religar) ao fim do pulso
                self._trabalhos.append({
                    "regra": {"nome": "pulso", "acoes": [
                        {"tipo": "gpio_desligar" if _num(a.get("valor", 1)) else "gpio_ligar",
                         "pino": pino}]},
                    "indice": 0,
                    "acordar_ms": agora_ms + int(_num(a.get("ms", 500))),
                })
            elif tipo == "pwm":
                self.hal.pwm_write(int(a["pino"]), int(_num(a.get("duty", 512))),
                                   int(_num(a.get("freq", 1000))))
            elif tipo == "esperar":
                return int(_num(a.get("ms", 1000)))
            elif tipo == "variavel_definir":
                self.variaveis[a.get("nome")] = _inteiro_se_der(_num(a.get("valor")))
            elif tipo == "variavel_somar":
                nome = a.get("nome")
                self.variaveis[nome] = _inteiro_se_der(
                    _num(self.variaveis.get(nome, 0)) + _num(a.get("valor", 1)))
            elif tipo == "mqtt_publicar":
                self.hal.mqtt_publish(a.get("topico") or "", self._texto(a.get("mensagem") or ""))
            elif tipo == "http":
                self.hal.http_request(a.get("metodo") or "GET", a.get("url") or "",
                                      self._texto(a.get("corpo") or ""))
            elif tipo == "registrar":
                self._log(self._texto(a.get("texto") or ""))
            elif tipo == "reiniciar":
                self.hal.restart()
            else:
                self._log("acao desconhecida: %s" % tipo)
        except Exception as e:
            self._log("erro na acao '%s': %s" % (tipo, e))
        return 0

    def _escrever(self, pino, valor):
        self._saidas[pino] = 1 if valor else 0
        self.hal.gpio_write(pino, self._saidas[pino])

    def _texto(self, texto):
        # {variavel} no texto vira o valor atual
        for nome, valor in self.variaveis.items():
            texto = texto.replace("{%s}" % nome, str(valor))
        return texto

    def _log(self, texto):
        self.ultimo_log.append(texto)
        if len(self.ultimo_log) > 50:
            self.ultimo_log.pop(0)
        try:
            self.hal.log(texto)
        except Exception:
            pass
