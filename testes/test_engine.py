import os
import sys
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "firmware"))
sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "ferramentas"))
from engine import Motor, validar_config  # noqa: E402
from simular import HalSimulado  # noqa: E402


def cfg(regras, variaveis=None):
    return {"schema": "ygg-esp32/1", "dispositivo": {"id": "t", "nome": "teste"},
            "variaveis": variaveis or {}, "regras": regras}


def regra(rid, gatilho, acoes, condicoes=None):
    return {"id": rid, "nome": rid, "ativo": True, "gatilho": gatilho,
            "condicoes": condicoes or [], "acoes": acoes}


class TestMotor(unittest.TestCase):
    def setUp(self):
        self.hal = HalSimulado()

    def test_boot_roda_uma_vez(self):
        m = Motor(cfg([regra("b", {"tipo": "boot"},
                             [{"tipo": "gpio_ligar", "pino": 2}])]), self.hal)
        m.tick(0)
        m.tick(100)
        self.assertEqual(self.hal.pinos[2], 1)
        self.assertEqual(m.ultimo_log.count("regra 'b' executou"), 1)

    def test_botao_descida_alterna_e_conta(self):
        m = Motor(cfg([regra("botao", {"tipo": "gpio", "pino": 4, "borda": "descida"},
                             [{"tipo": "gpio_alternar", "pino": 2},
                              {"tipo": "variavel_somar", "nome": "vezes", "valor": 1}])],
                      {"vezes": 0}), self.hal)
        self.hal.pinos[4] = 1
        m.tick(0)
        self.hal.pinos[4] = 0
        m.tick(100)   # apertou
        m.tick(200)   # continua apertado: nao repete
        self.hal.pinos[4] = 1
        m.tick(300)   # soltou
        self.hal.pinos[4] = 0
        m.tick(400)   # apertou de novo
        self.assertEqual(m.variaveis["vezes"], 2)
        self.assertEqual(self.hal.pinos[2], 0)  # alternou 2x, voltou a 0

    def test_intervalo_e_esperar_nao_trava_outra_regra(self):
        m = Motor(cfg([
            regra("lenta", {"tipo": "boot"},
                  [{"tipo": "esperar", "ms": 5000},
                   {"tipo": "gpio_ligar", "pino": 2}]),
            regra("rapida", {"tipo": "intervalo", "segundos": 1},
                  [{"tipo": "variavel_somar", "nome": "n", "valor": 1}]),
        ], {"n": 0}), self.hal)
        for t in range(0, 6001, 500):
            m.tick(t)
        self.assertEqual(self.hal.pinos.get(2), 1)   # esperou e ligou
        self.assertGreaterEqual(m.variaveis["n"], 5)  # rodou durante a espera

    def test_pulso_desliga_sozinho(self):
        m = Motor(cfg([regra("p", {"tipo": "manual", "nome": "vai"},
                             [{"tipo": "gpio_pulso", "pino": 5, "ms": 1000}])]), self.hal)
        m.evento_manual("vai")
        m.tick(0)
        self.assertEqual(self.hal.pinos[5], 1)
        m.tick(500)
        self.assertEqual(self.hal.pinos[5], 1)
        m.tick(1500)
        self.assertEqual(self.hal.pinos[5], 0)

    def test_condicao_variavel_bloqueia(self):
        m = Motor(cfg([regra("c", {"tipo": "manual", "nome": "vai"},
                             [{"tipo": "gpio_ligar", "pino": 2}],
                             [{"tipo": "variavel", "nome": "liberado",
                               "op": "==", "valor": 1}])],
                      {"liberado": 0}), self.hal)
        m.evento_manual("vai")
        m.tick(0)
        self.assertNotIn(2, self.hal.pinos)
        m.variaveis["liberado"] = 1
        m.evento_manual("vai")
        m.tick(100)
        self.assertEqual(self.hal.pinos[2], 1)

    def test_analogico_so_ao_cruzar(self):
        m = Motor(cfg([regra("a", {"tipo": "analogico", "pino": 1,
                                   "op": ">", "valor": 2000},
                             [{"tipo": "variavel_somar", "nome": "n", "valor": 1}])],
                      {"n": 0}), self.hal)
        self.hal.adcs[1] = 1000
        m.tick(0)
        self.hal.adcs[1] = 3000
        m.tick(100)
        m.tick(200)  # continua acima: nao repete
        self.hal.adcs[1] = 500
        m.tick(300)
        self.hal.adcs[1] = 2500
        m.tick(400)  # cruzou de novo
        self.assertEqual(m.variaveis["n"], 2)

    def test_horario_uma_vez_por_dia(self):
        m = Motor(cfg([regra("h", {"tipo": "horario", "hora": "18:30"},
                             [{"tipo": "gpio_ligar", "pino": 2}])]), self.hal)
        relogio = (2026, 12, 19, 18, 30, 0, 5, 353)
        m.tick(0, relogio)
        m.tick(1000, relogio)
        self.assertEqual(m.ultimo_log.count("regra 'h' executou"), 1)

    def test_mqtt_e_webhook_e_texto_com_variavel(self):
        m = Motor(cfg([
            regra("mq", {"tipo": "mqtt", "topico": "casa/luz", "contem": "ligar"},
                  [{"tipo": "gpio_ligar", "pino": 2},
                   {"tipo": "mqtt_publicar", "topico": "casa/luz/estado",
                    "mensagem": "ligada {vezes}"}]),
            regra("wh", {"tipo": "webhook", "nome": "rele"},
                  [{"tipo": "gpio_pulso", "pino": 5, "ms": 100}]),
        ], {"vezes": 3}), self.hal)
        m.evento_mqtt("casa/luz", "desliga")
        m.tick(0)
        self.assertNotIn(2, self.hal.pinos)  # 'contem' nao bateu
        m.evento_mqtt("casa/luz", "ligar agora")
        m.evento_webhook("rele")
        m.tick(100)
        self.assertEqual(self.hal.pinos[2], 1)
        self.assertEqual(self.hal.pinos[5], 1)
        self.assertEqual(self.hal.publicados, [("casa/luz/estado", "ligada 3")])

    def test_regra_quebrada_nao_derruba_motor(self):
        m = Motor(cfg([
            regra("quebrada", {"tipo": "boot"},
                  [{"tipo": "gpio_ligar", "pino": "nao-e-numero"}]),
            regra("boa", {"tipo": "boot"}, [{"tipo": "gpio_ligar", "pino": 2}]),
        ]), self.hal)
        m.tick(0)
        self.assertEqual(self.hal.pinos[2], 1)

    def test_validacao(self):
        self.assertEqual(validar_config(cfg([
            regra("ok", {"tipo": "boot"}, [{"tipo": "registrar", "texto": "oi"}])])), [])
        erros = validar_config({"schema": "errado", "regras": [
            regra("x", {"tipo": "nada"}, []),
            regra("x", {"tipo": "intervalo", "segundos": 0},
                  [{"tipo": "voar"}]),
        ]})
        self.assertGreaterEqual(len(erros), 4)


if __name__ == "__main__":
    unittest.main()
