sudo -n apt-get update --error-on=any
sudo -n env DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
  ca-certificates git android-sdk adb default-jdk-headless
adb version
javac -version
test -d /usr/lib/android-sdk
