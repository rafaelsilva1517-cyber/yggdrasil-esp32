import json
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "firmware"))
import main as fw  # noqa: E402
from engine import Motor  # noqa: E402


class HalFake(object):
    def gpio_read(self, pino):
        return 0

    def gpio_write(self, pino, valor):
        pass

    def adc_read(self, pino):
        return 0

    def log(self, texto):
        pass


def cfg():
    return {"schema": "ygg-esp32/1",
            "dispositivo": {"id": "t", "nome": "ESP32 teste"},
            "variaveis": {},
            "regras": [{"id": "r1", "nome": "r1", "ativo": True,
                        "gatilho": {"tipo": "webhook", "nome": "rele"},
                        "condicoes": [],
                        "acoes": [{"tipo": "gpio_ligar", "pino": 5}]}]}


class TestServidorLocal(unittest.TestCase):
    def setUp(self):
        self.cfg = cfg()
        self.motor = Motor(self.cfg, HalFake())
        self.tmp = tempfile.mkdtemp()
        self.config_antigo = fw.CONFIG_PATH
        fw.CONFIG_PATH = os.path.join(self.tmp, "config.json")
        fw._estado["reiniciar_ms"] = None

    def tearDown(self):
        fw.CONFIG_PATH = self.config_antigo

    def pedir(self, metodo, caminho, corpo=""):
        return fw.processar_pedido(metodo, caminho, corpo, self.motor,
                                   self.cfg, "192.168.1.50")

    def test_ping(self):
        codigo, corpo, _ = self.pedir("GET", "/ping")
        self.assertEqual(codigo, 200)
        dados = json.loads(corpo)
        self.assertEqual(dados["app"], "ygg-esp32")
        self.assertEqual(dados["ip"], "192.168.1.50")
        self.assertEqual(dados["regras"], 1)

    def test_log_desde(self):
        fw.registrar_log("[ygg] linha teste A")
        fw.registrar_log("[ygg] linha teste B")
        codigo, corpo, _ = self.pedir("GET", "/log?desde=0")
        dados = json.loads(corpo)
        textos = [t for _seq, t in dados["linhas"]]
        self.assertIn("[ygg] linha teste A", textos)
        ultimo = dados["ultimo"]
        _c, corpo2, _t = self.pedir("GET", "/log?desde=%d" % ultimo)
        self.assertEqual(json.loads(corpo2)["linhas"], [])

    def test_post_config_valida_grava_e_agenda_reinicio(self):
        novo = cfg()
        novo["regras"][0]["nome"] = "regra nova"
        codigo, corpo, _ = self.pedir("POST", "/config", json.dumps(novo))
        self.assertEqual(codigo, 200)
        self.assertTrue(json.loads(corpo)["ok"])
        with open(fw.CONFIG_PATH) as f:
            self.assertEqual(json.load(f)["regras"][0]["nome"], "regra nova")
        self.assertIsNotNone(fw._estado["reiniciar_ms"])

    def test_post_config_invalida_nao_grava(self):
        codigo, corpo, _ = self.pedir("POST", "/config", '{"schema":"errado"}')
        self.assertEqual(codigo, 400)
        self.assertFalse(os.path.exists(fw.CONFIG_PATH))
        codigo, _c, _t = self.pedir("POST", "/config", "nao e json")
        self.assertEqual(codigo, 400)

    def test_hook_e_descoberta(self):
        codigo, corpo, _ = self.pedir("GET", "/hook/rele")
        self.assertEqual((codigo, corpo), (200, "ok: rele"))
        self.assertEqual(self.motor._fila_eventos, [("webhook", "rele", "")])
        self.assertEqual(fw.resposta_descoberta("ESP32 teste", "192.168.1.50"),
                         "YGG-ESP32|ESP32 teste|192.168.1.50")


if __name__ == "__main__":
    unittest.main()
