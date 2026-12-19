# 🌳 YGG-ESP32 — regras estilo MacroDroid para ESP32-S3

Projeto separado da YGGDRASIL (integra depois): um editor simples de
**gatilho → condição → ação**, um arquivo JSON de regras e um firmware
MicroPython genérico que interpreta as regras na placa, sem recompilar
a cada mudança. Decisão do Rafael (2026-12-19): **funcionar primeiro,
segurança reforçada depois**, igual foi com a YGGDRASIL.

## Peças

| Pasta | O que é |
|---|---|
| `android/` | **App Yggdrasil Esp32** (APK em `android/out/`): conecta no ESP32-S3 pelo cabo OTG, editor MacroDroid (sensor de luz, relógio), cartão Wi-Fi (rede/senha pelo OTG), placa por Wi-Fi (descoberta na rede, terminal e regras sem cabo), detecta e grava o MicroPython oficial do ESP32-S3 pelo OTG (apagando a placa, com confirmação; inclui resetar firmware corrompido), envia firmware+regras e mostra o console. Guia: `android/GUIA.md`. |
| `editor/index.html` | Editor visual (abre no navegador, sem internet). Monta as regras e baixa o `config.json`. |
| `firmware/main.py` + `firmware/engine.py` | Firmware MicroPython: lê `config.json` e executa as regras na placa. |
| `firmware/segredos.exemplo.py` | Modelo de Wi-Fi/MQTT. Copiar como `segredos.py` **na placa**. |
| `exemplos/config.exemplo.json` | Exemplo pronto: LED pisca ao ligar, botão alterna LED, webhook pulsa relé. |
| `ferramentas/simular.py` | Simulador no PC: roda as regras sem placa. |
| `testes/test_engine.py` | Testes automáticos do motor de regras. |

## Testar sem placa (agora)

```sh
cd yggdrasil-esp32
python3 -m unittest discover -s testes      # testes do motor
python3 ferramentas/simular.py --segundos 8 --botao 4 --webhook rele
```

E abra `editor/index.html` no navegador para montar regras e simular rápido.

## GitHub e botao Atualizar

Projeto proprio: https://github.com/rafaelsilva1517-cyber/yggdrasil-esp32
(codigo publico, sem dados pessoais nem segredos — o `segredos.py` da placa
nunca entra). A cada push na `main`, o workflow
`.github/workflows/build-apk.yml` roda os testes, compila o APK e publica
uma Release `v0.2.<build>`. Builds: https://github.com/rafaelsilva1517-cyber/yggdrasil-esp32/actions

No app, a **⚙️ engrenagem no topo** abre as Configurações, com o botão
**🔄 Atualizar** (igual ao da YGGDRASIL) dentro: ele confere a
ultima Release, baixa o APK e instala por cima, mantendo as regras salvas.
A chave de assinatura e a mesma em todos os builds do workflow (cache do
Actions por enquanto; depois vai para GitHub Secrets, na fila de seguranca).

## Pelo celular (caminho principal)

Instalar o APK da ultima Release (ou `android/out/Yggdrasil-Esp32.apk`),
ligar o ESP32-S3 no cabo OTG,
Conectar → preencher o cartão **📶 Wi-Fi da placa** (opcional) → montar regras → **Enviar firmware + regras** (o Wi-Fi vai junto, ou **Enviar só o Wi-Fi**). A senha vai direto para o `segredos.py` na placa: não entra no `config.json`, no GitHub nem no console; no celular só fica salva se marcar "Lembrar senha". Detalhes e ligação
de teste em `android/GUIA.md`. Sem MicroPython na placa (ou com firmware
corrompido), o próprio app detecta o chip, confirma o apagamento e grava o
MicroPython oficial pelo OTG ao enviar as regras — computador não é mais
pré-requisito.

## Colocar na placa pelo computador (alternativa)

1. Instalar MicroPython no ESP32-S3 (firmware oficial em micropython.org,
   gravar com esptool/Thonny — uma vez só).
2. Copiar para a placa: `firmware/main.py`, `firmware/engine.py` e um
   `config.json` (o de `exemplos/`, renomeado, ou o baixado do editor).
   Com mpremote: `mpremote cp firmware/main.py firmware/engine.py :` e
   `mpremote cp exemplos/config.exemplo.json :config.json`.
3. Ligação do exemplo (3,3 V, nunca 5 V nos pinos):
   - LED: GPIO2 → resistor 220 Ω → LED → GND.
   - Botão: GPIO4 → botão → GND (pull-up interno já configurado).
   - Relé (opcional, módulo próprio): entrada de sinal no GPIO5.
4. Reiniciar a placa: o LED pisca uma vez (regra de boot). Apertar o
   botão alterna o LED e conta no log serial.
5. Wi-Fi/MQTT (opcional): Wi-Fi pelo cartão do app; MQTT/manual criando
   `segredos.py` na placa a partir do exemplo (o envio de Wi-Fi preserva o MQTT). Com Wi-Fi, a placa abre o servidor local na porta 8080 (só rede de
   casa): webhook em `http://<ip-da-placa>:8080/hook/rele`, terminal em
   `/log`, regras novas via `POST /config` (valida, grava e reinicia),
   `/ping` e `/reiniciar`; descoberta por UDP 8266 (o app acha a placa
   pelo botão **Procurar placa na rede**). No app, o cartão
   **📡 Placa por Wi-Fi** mostra o terminal e manda regras sem o cabo —
   primeira vez ainda é pelo OTG (Wi-Fi + firmware). O relógio sincroniza
   (horário em UTC no MVP — ajustar o fuso nas regras de horário).

## O que as regras sabem fazer (MVP)

- **Gatilhos:** ao ligar, intervalo, horário, botão/pino (subida/descida/
  mudança), sensor analógico cruzando valor, mensagem MQTT, webhook, manual.
- **Condições:** pino em 0/1, variável comparada, sensor analógico,
  entre horários (atravessa meia-noite).
- **Ações:** ligar/desligar/alternar/pulsar pino, PWM, esperar (sem travar
  as outras regras), definir/somar variável, publicar MQTT, chamar
  HTTP/webhook, registrar no log, reiniciar. `{variavel}` dentro de
  textos de log/MQTT/HTTP vira o valor atual.
- Regra quebrada registra o erro e não derruba as outras.

## Segurança — estado atual e depois

Agora: servidor local **sem senha** (webhook/terminal/regras, só rede de
casa, nunca expor na internet), segredos só no `segredos.py` da placa (Wi-Fi enviado pelo OTG com o
console silenciado na gravação), nada de senha no JSON de regras nem no GitHub. Depois (fila combinada): senha/token no servidor local, lista de
pinos protegidos, modo seguro se uma regra travar, backup/versionamento
das regras e integração com a YGGDRASIL (dispositivo como item da
árvore, estado e última execução visíveis, abrir o editor de lá).

## Formato do JSON (schema `ygg-esp32/1`)

```json
{"schema": "ygg-esp32/1",
 "dispositivo": {"id": "ygg-esp32-01", "nome": "ESP32-S3 da oficina"},
 "variaveis": {"vezes": 0},
 "regras": [{"id": "botao-led", "nome": "Botão alterna o LED", "ativo": true,
   "gatilho": {"tipo": "gpio", "pino": 4, "borda": "descida"},
   "condicoes": [],
   "acoes": [{"tipo": "gpio_alternar", "pino": 2}]}]}
```
