sudo -n apt-get update --error-on=any
sudo -n env DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
  ca-certificates git docker.io docker-cli docker-compose
sudo -n systemctl start docker
sudo -n docker version
docker compose version
