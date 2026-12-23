# The suite's gateway: the stock image plus git, which the suite runs inside the container to stage
# states (dirty files, fetched branches) in the gateway's own repositories.
# IGNITION picks the version (docker.sh --ignition; 8.3.10 unless given).
ARG IGNITION=8.3.10
FROM inductiveautomation/ignition:${IGNITION}
USER root
RUN apt-get update -qq && DEBIAN_FRONTEND=noninteractive apt-get install -y -qq --no-install-recommends git \
    && rm -rf /var/lib/apt/lists/*
USER 2003:2003
