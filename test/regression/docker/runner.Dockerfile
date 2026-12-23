# Runs run.sh --local: Node and Playwright's Chromium for the page checks, the docker CLI (the host's
# daemon, through its socket) for the gateway and git-server containers, JDK 17 to build the module,
# and the tools the suite calls (curl, unzip for project exports, ssh-keygen, python3).
FROM docker:29-cli AS cli
FROM mcr.microsoft.com/playwright:v1.63.0-noble
COPY --from=cli /usr/local/bin/docker /usr/local/bin/docker
RUN apt-get update -qq && DEBIAN_FRONTEND=noninteractive apt-get install -y -qq --no-install-recommends \
      python3 openssl git openjdk-17-jdk-headless curl unzip openssh-client \
    && rm -rf /var/lib/apt/lists/* \
    && npm install -g --silent playwright@1.63.0
ENV PLAYWRIGHT_DIR=/usr/lib/node_modules/playwright
