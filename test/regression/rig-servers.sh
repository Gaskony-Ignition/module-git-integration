# Runs ON the rig host (piped to `rig sh bash -s` by run.sh, with NAME, PORT, W_PW, R_PW
# FIXTURES (base64 tar) and GITSERVER (base64 gitserver.py) set ahead of it). Stands up the suite's git servers in two
# sidecar containers on the docker bridge (gitreg-NAME-srv, gitreg-NAME-sink), because a rig gateway cannot reach
# services on its host. Repositories and logs stay in /tmp/gitreg-NAME on the host, bind-mounted into both, and the
# servers run as the rig user so the suite's host-side git can still write to them:
#   PORT    dev       writer + reader, repos example-a, example-b, gateway
#   PORT+1  prod      same users, its own repos (example-a, gateway)
#   PORT+2  untrusted dev's repos behind a self-signed certificate the gateway does not trust
#   PORT+3  redirect  answers every request 302 to the sink, which is another container, so another host
#   PORT+4  sink      (in the sink container) dev's repos, logs anything that reaches it
# Prints BR=<srv container IP> and the test CA between CA-BEGIN/CA-END for the gateway's truststore.
set -euo pipefail
D=/tmp/gitreg-$NAME
IMG=python:3.15.3-alpine
UIDGID=$(id -u):$(id -g)
docker rm -f -v "gitreg-$NAME-srv" "gitreg-$NAME-sink" >/dev/null 2>&1 || true
rm -rf "$D"; mkdir -p "$D"/{dev,prod,work}; cd "$D"
for c in srv sink; do
  docker run -d --name "gitreg-$NAME-$c" --dns 1.1.1.1 --memory 256m -v "$D:$D" "$IMG" sleep 7200 >/dev/null
  docker exec "gitreg-$NAME-$c" apk add -q --no-cache git git-daemon >/dev/null
done
ip_of() { docker inspect -f '{{.NetworkSettings.Networks.bridge.IPAddress}}' "gitreg-$NAME-$1"; }
BR=$(ip_of srv); SINK=$(ip_of sink)

openssl req -x509 -newkey rsa:2048 -nodes -days 2 -subj "/CN=gitreg test CA $NAME" \
  -keyout ca.key -out ca.crt 2>/dev/null
openssl req -newkey rsa:2048 -nodes -subj "/CN=$BR" -keyout srv.key -out srv.csr 2>/dev/null
printf 'subjectAltName=IP:%s,IP:%s\n' "$BR" "$SINK" > san.ext
openssl x509 -req -in srv.csr -CA ca.crt -CAkey ca.key -CAcreateserial -days 2 -extfile san.ext \
  -out srv.crt 2>/dev/null
openssl req -x509 -newkey rsa:2048 -nodes -days 2 -subj "/CN=$BR" -addext "subjectAltName=IP:$BR" \
  -keyout self.key -out self.crt 2>/dev/null
umask 077
printf 'writer:%s:writer\nreader:%s:reader\n' "$W_PW" "$R_PW" > users
umask 022

echo "$FIXTURES" | base64 -d | tar -xmf - -C work
seed() {  # seed <root> <repo> <fixture-folder|empty>
  git init -q --bare -b main "$1/$2.git"
  git -C "$1/$2.git" config http.receivepack true
  rm -rf work/seed; mkdir work/seed
  if [ -n "$3" ]; then cp -r "work/$3/." work/seed/; else echo "seed" > work/seed/README; fi
  git -C work/seed init -q -b main
  git -C work/seed -c user.name=fixture -c user.email=fixture@example.com add -A
  git -C work/seed -c user.name=fixture -c user.email=fixture@example.com commit -qm "Fixture $2"
  git -C work/seed push -q "$D/$1/$2.git" main
}
seed dev example-a Example_A
seed dev example-b Example_B
git init -q --bare -b main dev/gateway.git; git -C dev/gateway.git config http.receivepack true
seed prod example-a Example_A
git init -q --bare -b main prod/gateway.git; git -C prod/gateway.git config http.receivepack true
chmod -R a+rwX "$D/dev" "$D/prod"

S=$D/gitserver.py; echo "$GITSERVER" | base64 -d > "$S"
start() {  # start <container> <name> <port> <root> <cert> [redirect]
  docker exec -d -u "$UIDGID" -e HOME=/tmp "gitreg-$NAME-$1" python3 "$S" "$NAME-$2" 0.0.0.0 "$3" "$D/$4" "$D/$5.crt" "$D/$5.key" "$D/users" "$D/requests.log" ${6:-}
}
start srv dev "$PORT" dev srv
start srv prod "$((PORT + 1))" prod srv
start srv untrusted "$((PORT + 2))" dev self
start srv redirect "$((PORT + 3))" dev srv "https://$SINK:$((PORT + 4))"
start sink sink "$((PORT + 4))" dev srv
# A loaded host takes a few seconds to start the Pythons; wait up to 30 s for each.
up() { docker exec "gitreg-$NAME-$1" python3 -c "import socket; socket.create_connection(('127.0.0.1', $2), 1)" 2>/dev/null; }
for p in 0 1 2 3; do
  for _ in $(seq 60); do up srv $((PORT + p)) && break; sleep 0.5; done
  up srv $((PORT + p)) || { echo "server on $((PORT + p)) did not start"; exit 1; }
done
for _ in $(seq 60); do up sink $((PORT + 4)) && break; sleep 0.5; done
up sink $((PORT + 4)) || { echo "sink on $((PORT + 4)) did not start"; exit 1; }
echo "BR=$BR"
echo CA-BEGIN; cat ca.crt; echo CA-END
