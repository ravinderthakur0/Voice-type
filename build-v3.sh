#!/usr/bin/env bash
# VoiceType v3 release build (arm64). See BUILD_NOTES.md for the full recipe.
set -euo pipefail

export PATH=$HOME/sdk/flutter350/bin:$HOME/sdk/jdk17/bin:$HOME/sdk/android-sdk/platform-tools:$HOME/sdk/android-sdk/cmdline-tools/latest/bin:$PATH
export JAVA_HOME=$HOME/sdk/jdk17 ANDROID_HOME=$HOME/sdk/android-sdk ANDROID_SDK_ROOT=$HOME/sdk/android-sdk
export GRADLE_USER_HOME=$HOME/.gradle
export JAVA_TOOL_OPTIONS="-Djava.net.preferIPv4Stack=true"

# Proxy + trust store, parsed from $https_proxy at build time (never hardcoded).
auth="${https_proxy#*://}"; auth="${auth%%@*}"
phost="${https_proxy#*@}"; phost="${phost%%:*}"; pport="${https_proxy##*:}"
puser="${auth%%:*}"; ppass="${auth#*:}"
export GRADLE_OPTS="-Djava.net.preferIPv4Stack=true \
 -Dhttp.proxyHost=$phost -Dhttp.proxyPort=$pport -Dhttp.proxyUser=$puser -Dhttp.proxyPassword=$ppass \
 -Dhttps.proxyHost=$phost -Dhttps.proxyPort=$pport -Dhttps.proxyUser=$puser -Dhttps.proxyPassword=$ppass \
 -Dhttp.nonProxyHosts=localhost -Dhttps.nonProxyHosts=localhost \
 -Djdk.http.auth.tunneling.disabledSchemes= \
 -Djavax.net.ssl.trustStore=$HOME/sdk/egress.jks -Djavax.net.ssl.trustStorePassword=changeit"

# Temporary gradle.properties (proxy password must not be left on disk).
cat > "$HOME/.gradle/gradle.properties" <<EOF
systemProp.http.proxyHost=$phost
systemProp.http.proxyPort=$pport
systemProp.http.proxyUser=$puser
systemProp.http.proxyPassword=$ppass
systemProp.https.proxyHost=$phost
systemProp.https.proxyPort=$pport
systemProp.https.proxyUser=$puser
systemProp.https.proxyPassword=$ppass
systemProp.http.nonProxyHosts=localhost
systemProp.https.nonProxyHosts=localhost
systemProp.java.net.preferIPv4Stack=true
systemProp.javax.net.ssl.trustStore=$HOME/sdk/egress.jks
systemProp.javax.net.ssl.trustStorePassword=changeit
org.gradle.workers.max=2
EOF
trap 'rm -f "$HOME/.gradle/gradle.properties"' EXIT

cd ~/workspace/voice-type-apk
flutter build apk --release --target-platform android-arm64
echo "BUILD DONE"
ls -la build/app/outputs/flutter-apk/
