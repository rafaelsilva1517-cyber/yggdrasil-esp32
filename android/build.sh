#!/bin/bash
# Compila o APK do Yggdrasil Esp32 sem Gradle: javac + d8 + aapt2 + apksigner.
# Local: toolchain em ../.toolchain (JDK 17 + Android platform 34/build-tools).
# GitHub Actions: usa o JDK/Android SDK do runner (ANDROID_HOME).
# Versao: VERSION_NAME/VERSION_CODE do ambiente (workflow) ou padrao local.
set -e
cd "$(dirname "$0")"

VERSION_NAME="${VERSION_NAME:-0.2.0}"
VERSION_CODE="${VERSION_CODE:-2}"
# O workflow passa so o numero do build (expressao do GitHub nao soma);
# a soma da base 1000 acontece aqui, para o codigo sempre crescer.
if [ "$VERSION_CODE" -le 1000 ]; then
  VERSION_CODE=$((1000 + VERSION_CODE))
fi

if [ -n "$ANDROID_HOME" ] && [ -d "$ANDROID_HOME/platforms/android-34" ]; then
  BT="$ANDROID_HOME/build-tools/34.0.0"
  AJAR="$ANDROID_HOME/platforms/android-34/android.jar"
else
  TC="$(cd ../.toolchain && pwd)"
  export JAVA_HOME="$TC/jdk"
  export PATH="$JAVA_HOME/bin:$PATH"
  BT="$TC/sdk/build-tools/34.0.0"
  AJAR="$TC/sdk/platforms/android-34/android.jar"
fi

# firmware embutido no APK (assets) sempre igual ao da pasta firmware/
cp ../firmware/engine.py ../firmware/main.py assets/

rm -rf build && mkdir -p build/classes build/dex out
javac -source 8 -target 8 -encoding UTF-8 -cp "$AJAR" -d build/classes \
  $(find src -name '*.java')
"$BT/d8" --lib "$AJAR" --min-api 26 --output build/dex \
  $(find build/classes -name '*.class')
"$BT/aapt2" compile --dir res -o build/res.zip
"$BT/aapt2" link -o build/sem-assinatura.apk -I "$AJAR" \
  --manifest AndroidManifest.xml -A assets \
  --min-sdk-version 26 --target-sdk-version 34 \
  --version-code "$VERSION_CODE" --version-name "$VERSION_NAME" \
  build/res.zip
(cd build/dex && zip -q ../sem-assinatura.apk classes.dex)
"$BT/zipalign" -f 4 build/sem-assinatura.apk build/alinhado.apk
# Chave de assinatura: a mesma sempre, para o Atualizar instalar por cima.
# No GitHub Actions ela vem do cache do workflow (segredo de verdade depois).
if [ ! -f debug.keystore ]; then
  keytool -genkeypair -keystore debug.keystore -storepass android -keypass android \
    -alias ygg-esp32 -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Yggdrasil Esp32, O=Rafael, C=BR" >/dev/null 2>&1
fi
"$BT/apksigner" sign --ks debug.keystore --ks-pass pass:android \
  --key-pass pass:android --out out/Yggdrasil-Esp32.apk build/alinhado.apk
"$BT/apksigner" verify --print-certs out/Yggdrasil-Esp32.apk | head -2
"$BT/aapt2" dump badging out/Yggdrasil-Esp32.apk | head -3
ls -la out/Yggdrasil-Esp32.apk
