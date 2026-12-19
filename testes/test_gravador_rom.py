"""Testa o gravador ROM (Java) com uma ROM simulada, sem placa."""
import pathlib
import shutil
import subprocess
import tempfile
import unittest

RAIZ = pathlib.Path(__file__).resolve().parent.parent


@unittest.skipUnless(shutil.which("javac") and shutil.which("java"),
                     "javac/java nao disponiveis")
class TesteGravadorRom(unittest.TestCase):
    def test_protocolo_rom(self):
        with tempfile.TemporaryDirectory() as tmp:
            fontes = [
                str(RAIZ / "android/src/br/yggdrasil/esp32/EspRomFlasher.java"),
                str(RAIZ / "testes/TesteGravadorRom.java"),
            ]
            subprocess.run(["javac", "-d", tmp] + fontes,
                           check=True, capture_output=True, text=True)
            saida = subprocess.run(["java", "-cp", tmp, "TesteGravadorRom"],
                                   check=True, capture_output=True, text=True)
            self.assertIn("TODOS OK", saida.stdout)


if __name__ == "__main__":
    unittest.main()
