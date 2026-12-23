# The suite's TLS git servers (gitserver.py) and the tools rig-servers.sh uses to seed them.
FROM python:3.15.3-alpine
RUN apk add -q --no-cache git git-daemon bash openssl gnupg
