sudo -n apt-get update --error-on=any
sudo -n env DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
  ca-certificates git python3 python3-pip python3-venv build-essential
python3 --version
python3 -m pip --version
