# Avisos de terceiros

## Droidputer (gravador ESP32-S3 pelo OTG)

O gravador do bootloader ROM em
`android/src/br/yggdrasil/esp32/EspRomFlasher.java` (e as sequências de
reset DTR/RTS em `UsbSerial.java`) foi adaptado para Java a partir do
projeto aberto **Droidputer**, de Felipe Cavalcanti:

- Projeto: https://github.com/fcavalcantirj/droidputer
- Licença: MIT

MIT License

Copyright (c) 2026 Felipe Cavalcanti

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.

A sequência de comandos segue o protocolo serial do bootloader ROM da
Espressif, como documentado pelo projeto esptool (nenhum código do esptool
foi copiado).

## MicroPython

O aplicativo baixa o firmware oficial do MicroPython para ESP32-S3 de
https://micropython.org/download/ESP32_GENERIC_S3/ no momento da gravação
(nenhum binário do MicroPython é distribuído neste repositório).
MicroPython é software livre sob a licença MIT:
https://github.com/micropython/micropython
