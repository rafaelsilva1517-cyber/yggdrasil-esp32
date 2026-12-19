# 🌳 Yggdrasil Esp32 — app Android (OTG)

App separado da YGGDRASIL, visual no mesmo estilo (cartões verdes escuros).
Objetivo primeiro (Rafael, 2026-12-19): **conectar no ESP32-S3 pelo cabo
OTG e colocar regras complexas estilo MacroDroid** — sensor de luz e
relógio — sem terminal. Funcional primeiro, segurança depois.

APK pronto: `out/Yggdrasil-Esp32.apk` (v0.1.0, Android 8+).
Recompilar: `./build.sh` (usa a toolchain em `../.toolchain`).

## O que ele faz

1. **Conectar no ESP32 (OTG)** — procura a placa no USB, pede a permissão
   do Android e abre a serial a 115200. Reconhece:
   - USB nativo do ESP32-S3 (CDC-ACM, VID 303A);
   - placas com CP210x (10C4) e CH340/CH341 (1A86).
   Ligar o cabo com o app fechado também abre o app (device filter).
2. **Regras estilo MacroDroid** (cartões, sem canvas):
   - 💡 **Sensor de luz**: sensor no pino X (ADC) → SE luz maior/menor que
     valor → ligar/desligar pino Y. Opções: voltar ao contrário ao sair da
     condição e mostrar a leitura no console a cada 5 s (para calibrar o
     valor: leitura vai de 0 a 4095).
   - 🕐 **Relógio (hora)**: SE o relógio marcar HH:MM → ligar/desligar
     pino Y, com opção de desligar depois de N minutos. A hora do celular
     vai junto no envio e acerta o relógio da placa.
   - Quantas regras quiser dos dois tipos; ficam salvas no celular.
3. **📶 Wi-Fi da placa** — nome da rede (SSID) e senha pelo cabo OTG:
   **Enviar só o Wi-Fi e reiniciar**, ou deixar marcado para ir junto com
   firmware/regras. A senha vai direto para o `segredos.py` na placa
   (preserva o MQTT que já estiver lá), com o console silenciado na
   gravação: não aparece no console, não entra no `config.json` nem no
   GitHub. No celular, só fica salva se marcar **Lembrar senha**.
   **Apagar Wi-Fi da placa** faz a placa esquecer rede/senha.
4. **Enviar firmware + regras** — grava `engine.py`, `main.py` (firmware
   embutido no APK) e `config.json` na placa pelo REPL do MicroPython e
   reinicia. **Enviar só as regras** troca só o `config.json`.
5. **Console da placa** — mostra o log serial (`[ygg] …`), leitura do
   sensor e erros. Botões: desconectar, reiniciar placa, limpar console,
   ver o JSON gerado.

Depois do envio a placa executa sozinha; o celular pode desligar o cabo.

## Primeiro teste (hardware)

**MicroPython pelo OTG**: o cartão 🐍 detecta se a placa já tem MicroPython.
Ao enviar as regras: com MicroPython, vai só o Python; sem MicroPython, o
app pede confirmação (apaga a placa inteira), detecta o chip (só grava
ESP32-S3), baixa o MicroPython oficial de micropython.org, grava pelo cabo,
confere o MD5, reinicia, espera a placa responder e só então envia as
regras. O botão **🛠️ Resetar firmware corrompido** faz o mesmo apagando e
reinstalando. Variante Octal PSRAM (N8R8/N16R8) e tamanho de flash de
reserva ficam no cartão; o tamanho da flash é detectado quando possível.
Se a placa não entrar no modo de gravação sozinha (firmware atual segurando
o USB), segure **BOOT**, ligue o cabo OTG, solte o BOOT e toque de novo.
O app envia o
firmware de regras + config por cima dele.

Ligação de teste (3,3 V — nunca 5 V nos pinos):

- Sensor de luz (LDR ou módulo analógico): saída analógica no **GPIO4**,
  alimentação 3,3 V e GND. LDR solto: divisor com resistor de 10 kΩ.
- Saída: LED no **GPIO5** → resistor 220 Ω → LED → GND
  (ou entrada de sinal de módulo relé no GPIO5).
- Cabo OTG do celular na placa; abrir o app; **Conectar**; aceitar a
  permissão USB.
- Regra de luz já vem pronta (pino 4, maior que 2000, liga pino 5) e a de
  relógio (18:00, liga pino 5). Ajustar e tocar em
  **Enviar firmware + regras**.
- Conferir no console: placa reinicia, mostra as regras ativas e a
  leitura da luz a cada 5 s. Cobrir/descobrir o sensor: LED liga/desliga
  ao cruzar o valor. Para testar o relógio rápido, pôr a hora para
  1–2 minutos à frente e enviar de novo.

Se algo falhar, mandar o texto do console: é ele que diz onde parou
(permissão, REPL sem resposta = sem MicroPython, pino errado etc.).

## Limites do MVP (de propósito)

- Regras no app: sensor de luz e relógio. O motor na placa já sabe mais
  (botão, intervalo, MQTT, webhook, PWM…); novos cartões entram no editor
  conforme o uso.
- Relógio da placa sem bateria: se ficar sem energia, a hora volta para a
  do último envio (ou NTP, se o Wi-Fi estiver configurado pelo cartão Wi-Fi do app). Reenviar as regras acerta.
- Placa por Wi-Fi: depois da primeira vez pelo OTG (Wi-Fi + firmware),
  o cartão **📡 Placa por Wi-Fi** acha a placa na rede (Procurar),
  mostra o terminal no Console e manda regras/reinício sem o cabo.
  Celular e placa precisam estar na mesma rede.
- Segurança simples por enquanto: servidor local sem senha, só rede de
  casa (nunca expor na internet).
  Depois: pinos protegidos, confirmação para relé, backup das regras na
  YGGDRASIL.
