FROM eclipse-temurin:25-jre-noble

RUN apt-get update \
    && apt-get install -y --no-install-recommends iproute2 nftables procps \
    && rm -rf /var/lib/apt/lists/* \
    && mkdir -p /var/lib/muxon-edge

COPY build/install/muxon-edge-agent /opt/muxon-edge-agent

VOLUME /var/lib/muxon-edge

# Runs as root because a container gives added capabilities only to root. Start it with
# --cap-drop ALL --cap-add NET_ADMIN, so root can do nothing but configure the network.
ENTRYPOINT ["/opt/muxon-edge-agent/bin/muxon-edge-agent"]
