#!/usr/bin/env bash
# Fails if a running container can open a connection to an outside host or
# resolve an outside name, or if the rule that stops them is missing
# (oc-agent-sandbox-setup.sh). The test stack runs as Docker's own processes,
# outside every limit on the agent's users, and the agent's tests can steer it,
# for example through Elasticsearch's remote-cluster settings.
#
# Probes run as root in each container's network namespace, so they take the
# container's own route out. Run it once the verify environment is up. Each
# container must resolve its own name, which holds on Compose's own networks
# (Docker's resolver at 127.0.0.11); one on the default bridge would fail.
#
# Usage: oc-agent-container-egress-check.sh
set -uo pipefail

dns_probe="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/oc-agent-dns-probe.py"
fail=0
problem() {
  echo "::error title=Container egress::$1"
  fail=1
}

for ipt in iptables ip6tables; do
  for bridge in docker0 'br-+'; do
    if ! sudo -n "$ipt" -C DOCKER-USER -i "$bridge" -j OC_CONTAINER_OUT 2>/dev/null; then
      problem "${ipt} does not hold traffic from ${bridge} to OC_CONTAINER_OUT"
    fi
  done
  # The whole chain, in order: an empty chain, or a RETURN before the REJECT,
  # would let traffic out while the jumps above still pass.
  reject=icmp-port-unreachable
  [ "$ipt" = ip6tables ] && reject=icmp6-port-unreachable
  expected="-N OC_CONTAINER_OUT
-A OC_CONTAINER_OUT -o docker0 -j RETURN
-A OC_CONTAINER_OUT -o br-+ -j RETURN
-A OC_CONTAINER_OUT -j REJECT --reject-with ${reject}"
  if [ "$(sudo -n "$ipt" -S OC_CONTAINER_OUT 2>/dev/null)" != "$expected" ]; then
    problem "${ipt}'s OC_CONTAINER_OUT chain does not reject the containers' outside traffic"
  fi
done

if [ "$(sudo -n jq -c '.dns' /etc/docker/daemon.json 2>/dev/null)" != '["192.0.2.53"]' ] \
   || ! sudo -n iptables -C OUTPUT -d 192.0.2.53 -j REJECT 2>/dev/null; then
  problem "Docker's resolver can forward the containers' lookups"
fi

if ! ids=$(docker ps -q); then
  problem "cannot list the running containers"
  ids=
fi
checked=0
while read -r id; do
  [ -n "$id" ] || continue
  if ! info=$(docker inspect -f '{{.Name}}|{{.State.Pid}}|{{.HostConfig.NetworkMode}}' "$id"); then
    problem "cannot inspect container ${id}"
    continue
  fi
  IFS='|' read -r name pid mode <<< "$info"
  name=${name#/}
  if ! [[ "$pid" =~ ^[0-9]+$ ]] || [ "$pid" -le 1 ]; then
    problem "${name} has no running process to probe"
    continue
  fi
  if [ "$mode" = host ]; then
    problem "${name} runs on the host's network"
    continue
  fi
  in_ns() { sudo -n nsenter --net="/proc/${pid}/ns/net" -- "$@"; }
  for target in 1.1.1.1/443 8.8.8.8/53 2606:4700:4700::1111/443 168.63.129.16/80; do
    if in_ns timeout 10 bash -c 'exec 3<>"/dev/tcp/${1%/*}/${1##*/}"' _ "$target" 2>/dev/null; then
      problem "${name} connects to ${target%/*}"
    fi
  done
  # The container's own name must resolve first: a resolver that never answers
  # would otherwise pass for one that refuses outside names.
  server=$(sudo -n awk '$1 == "nameserver" { print $2; exit }' "/proc/${pid}/root/etc/resolv.conf" 2>/dev/null)
  if [ -z "$server" ] || ! in_ns python3 -I "$dns_probe" "$server" "$name" >/dev/null; then
    problem "name lookups from ${name} cannot be tested"
  elif in_ns python3 -I "$dns_probe" "$server" github.com >/dev/null; then
    problem "${name} resolves outside names"
  fi
  checked=$((checked + 1))
done <<< "$ids"

if [ "$fail" -eq 0 ]; then
  echo "Container egress: ${checked} running container(s) reach no outside host and resolve no outside name."
fi
exit "$fail"
