sudo -n apt-get update --error-on=any
sudo -n env DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
  ca-certificates git openjdk-21-jdk-headless maven
javac -version 2>&1 | grep "^javac 21[.]"
mvn --version
