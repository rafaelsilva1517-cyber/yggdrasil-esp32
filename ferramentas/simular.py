#!/usr/bin/env python3
"""Simulador YGG-ESP32: roda as regras no PC, sem placa.

Uso:
  python3 ferramentas/simular.py [config.json] [--segundos 10]
      [--botao 4] [--webhook rele] [--mqtt topico=mensagem]

--botao P simula apertar/soltar o botao no pino P (1s apertado, a cada 3s).
"""
import argparse
import json
import os
import sys

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "firmware"))
from engine import Motor, validar_config  # noqa: E402


class HalSimulado(object):
    def __init__(self):
        self.pinos = {}
        self.adcs = {}
        self.publicados = []
        self.chamadas_http = []

    def gpio_read(self, pino):
        return self.pinos.get(pino, 1)  # pull-up: solto = 1

    def gpio_write(self, pino, valor):
        self.pinos[pino] = 1 if valor else 0
        print("  GPIO%d = %d" % (pino, self.pinos[pino]))

    def adc_read(self, pino):
        return self.adcs.get(pino, 0)

    def pwm_write(self, pino, duty, freq):
        print("  PWM GPIO%d duty=%d freq=%d" % (pino, duty, freq))

    def log(self, texto):
        print("  log:", texto)

    def mqtt_publish(self, topico, mensagem):
        self.publicados.append((topico, mensagem))
        print("  MQTT -> %s: %s" % (topico, mensagem))

    def http_request(self, metodo, url, corpo):
        self.chamadas_http.append((metodo, url, corpo))
        print("  HTTP %s %s %s" % (metodo, url, corpo))

    def restart(self):
        print("  (reiniciaria a placa)")


def main():
    ap = argparse.ArgumentParser(description="Simula regras YGG-ESP32 no PC")
    ap.add_argument("config", nargs="?",
                    default=os.path.join(os.path.dirname(__file__), "..",
                                         "exemplos", "config.exemplo.json"))
    ap.add_argument("--segundos", type=float, default=10)
    ap.add_argument("--botao", type=int, default=None,
                    help="pino do botao simulado (aperta a cada 3s)")
    ap.add_argument("--webhook", default=None, help="dispara este webhook em t=2s")
    ap.add_argument("--mqtt", default=None, help="topico=mensagem em t=2s")
    args = ap.parse_args()

    with open(args.config) as f:
        cfg = json.load(f)
    erros = validar_config(cfg)
    if erros:
        print("config invalida:")
        for e in erros:
            print(" -", e)
        return 1

    hal = HalSimulado()
    motor = Motor(cfg, hal)
    print("Simulando '%s' por %.0fs (%d regras ativas)"
          % ((cfg.get("dispositivo") or {}).get("nome", "?"),
             args.segundos, len(motor.regras)))
    passo_ms = 50
    total_ms = int(args.segundos * 1000)
    disparou_extra = False
    for agora in range(0, total_ms + 1, passo_ms):
        if args.botao is not None:
            # apertado (0) entre 1.0-2.0s, 4.0-5.0s, 7.0-8.0s...
            hal.pinos[args.botao] = 0 if (agora % 3000) >= 1000 and (agora % 3000) < 2000 else 1
        if agora >= 2000 and not disparou_extra:
            disparou_extra = True
            if args.webhook:
                print("[t=%.1fs] webhook '%s'" % (agora / 1000, args.webhook))
                motor.evento_webhook(args.webhook)
            if args.mqtt:
                topico, _, msg = args.mqtt.partition("=")
                print("[t=%.1fs] mqtt %s=%s" % (agora / 1000, topico, msg))
                motor.evento_mqtt(topico, msg)
        motor.tick(agora, (2026, 12, 19, 12, 0, agora // 1000, 5, 353))
    print("Fim. Variaveis:", motor.variaveis, "| Pinos:", hal.pinos)
    return 0


if __name__ == "__main__":
    sys.exit(main())
