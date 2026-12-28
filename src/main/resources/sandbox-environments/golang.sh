sudo -n apt-get update --error-on=any
sudo -n env DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
  ca-certificates git golang-go build-essential
go version
