#!/usr/bin/env bash
# Prepare an ephemeral Ubuntu hosted runner before the credential exchange.
set -euo pipefail

root=${1:?usage: prepare-hosted-docker.sh /absolute/fixture-directory}
[[ "$root" = /* ]]
fixtures=$(dirname -- "$0")
catalog=$fixtures/hosted-docker-fixtures.txt
arch=$(dpkg --print-architecture)
case "$arch" in
  amd64) checksum=50cde0e1124c2f028792ca66ab6b3949730ec38768dca1ef93d669802275ddd9 ;;
  arm64) checksum=b565c1ae4fbd4df4892e771edf121e4308db5b4699402b45768d00cda52ea2e9 ;;
  *) echo "Unsupported isolated Docker architecture: $arch" >&2; exit 1 ;;
esac
mkdir -p "$root/registry"
install -m 644 "$fixtures/hosted-docker-registry.yml" "$root/registry.yml"
tmp=$(mktemp -d)
registry="ctd-fixture-prep-$(cat /proc/sys/kernel/random/uuid)"
cleanup() {
  docker rm -fv "$registry" >/dev/null || true
  rm -rf -- "$tmp"
}
trap cleanup EXIT
pkg="sysbox-ce_0.7.2.linux_${arch}.deb"
curl --retry 3 --fail --silent --show-error --location \
  "https://github.com/nestybox/sysbox/releases/download/v0.7.2/$pkg" -o "$tmp/$pkg"
(cd "$tmp" && echo "$checksum  $pkg" | sha256sum --check)
sudo apt-get update -qq
sudo env DEBIAN_FRONTEND=noninteractive apt-get install -y -qq skopeo "$tmp/$pkg"
docker info --format '{{json .Runtimes}}' | jq -e 'has("sysbox-runc")' >/dev/null
engine=docker.io/library/docker@sha256:9e79b879b177fbd72c34376a3dd3d91747da5db49e1f560f76aea59561471977
registry_image=docker.io/library/registry@sha256:a3d8aaa63ed8681a604f1dea0aa03f100d5895b6a58ace528858a7b332415373
docker pull "$engine"
docker pull "$registry_image"

# The writable registry exists only during trusted fixture preparation. Each partition
# mounts the same immutable blobs read-only and pulls only the layers its test needs.
docker run -d --name "$registry" --pull=never -p 127.0.0.1::5000 \
  --mount "type=bind,src=$root/registry,dst=/var/lib/registry" "$registry_image" >/dev/null
endpoint=$(docker port "$registry" 5000/tcp)
curl --retry 10 --retry-connrefused --retry-delay 1 --fail --silent "http://$endpoint/v2/" >/dev/null
while read -r ref digest; do
  [[ "$digest" =~ ^sha256:[a-f0-9]{64}$ ]]
  repo=${ref%:*}
  source="docker.io/$repo@$digest"
  if [[ "$repo" == localstack/localstack ]]; then
    # LocalStack fetches its Kinesis implementation on first use. Bake the locked package
    # into this fixture here, before the workload loses network access.
    docker pull "$source"
    docker build --build-arg "LOCALSTACK_SOURCE=$source" -t "$endpoint/$ref" "$fixtures/hosted-docker-localstack"
    docker push "$endpoint/$ref"
    continue
  fi
  skopeo --override-os linux --override-arch "$arch" copy --retry-times 3 --dest-tls-verify=false \
    "docker://$source" "docker://$endpoint/$ref"
  if [[ "$repo" == library/busybox ]]; then
    docker pull "$source"
    docker tag "$source" busybox:latest
    docker save -o "$root/images.tar" busybox:latest
  fi
done < "$catalog"
sudo chmod -R a+rX "$root/registry"
chmod a+r "$root/images.tar"
