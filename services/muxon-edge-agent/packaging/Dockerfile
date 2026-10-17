FROM eclipse-temurin:25-jre-noble

RUN useradd --system --create-home --home-dir /var/lib/muxon-edge \
    --shell /usr/sbin/nologin muxon-edge

COPY build/install/muxon-edge-agent /opt/muxon-edge-agent

USER muxon-edge
ENTRYPOINT ["/opt/muxon-edge-agent/bin/muxon-edge-agent"]
