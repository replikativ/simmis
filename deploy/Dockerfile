# Simmis with gVisor, see doc/deploy.md. Build from the root of the repository:
#   docker build -f deploy/Dockerfile -t simmis .

FROM node:22-trixie-slim AS node

FROM debian:trixie-slim AS gvisor
ARG GVISOR=20261224.0
ARG GVISOR_SHA512_amd64=9936577ace87ed5e56bd3e07f8f6d3e5bb0d368795f6069117f996d0e742197cdeb6eb2d755278affe564751709c28514daab5f6d1c02b5f87f25d7f72fc39a0
ARG GVISOR_SHA512_arm64=82dcd452735e54762b0fb679cfc1158c7f9cd5d5048de1a3524af8b9c723517b9f4281dd419f7cd48583a26d03cca4a270e31eb52e9149163ab9b293860df3e1
RUN apt-get update && apt-get install -y --no-install-recommends bzip2 ca-certificates curl
RUN set -e; case "$(dpkg --print-architecture)" in \
      amd64) arch=x86_64 sum=$GVISOR_SHA512_amd64 ;; \
      arm64) arch=aarch64 sum=$GVISOR_SHA512_arm64 ;; \
      *) echo "gVisor has no release for this processor" >&2; exit 1 ;; esac; \
    curl -fsSLo /g.tar.bz2 "https://storage.googleapis.com/gvisor/releases/release/$GVISOR/$arch/gvisor.tar.bz2"; \
    echo "$sum  /g.tar.bz2" | sha512sum -c -; \
    mkdir /opt/gvisor; tar -xjf /g.tar.bz2 -C /opt/gvisor; chown -R root:root /opt/gvisor; chmod -R a+rX,go-w /opt/gvisor

FROM clojure:temurin-25-tools-deps-trixie-slim AS simmis
# What agents can run is what is in /usr of this image: Python and Node.
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates curl git openssl procps python3 util-linux \
    && rm -rf /var/lib/apt/lists/*
COPY --from=node /usr/local/bin/node /usr/bin/node
COPY --from=node /usr/local/lib/node_modules/npm /usr/lib/node_modules/npm
RUN ln -s ../lib/node_modules/npm/bin/npm-cli.js /usr/bin/npm && ln -s ../lib/node_modules/npm/bin/npx-cli.js /usr/bin/npx
WORKDIR /simmis
COPY sheet/deps.edn sheet/
COPY runtime/deps.edn runtime/
COPY starter/deps.edn starter/
COPY desktop/deps.edn desktop/
# Everything that the server loads is in the image, and it starts without a network.
RUN cd desktop && clojure -P -M:server:machines

FROM simmis AS client
RUN cd desktop && clojure -P -M:build
COPY desktop/package.json desktop/package-lock.json desktop/
RUN npm ci --prefix desktop
COPY . .
RUN ./scripts/build.sh release

FROM simmis
COPY --from=gvisor /opt/gvisor /opt/gvisor
COPY . .
COPY --from=client /simmis/desktop/target desktop/target
ENV XDG_STATE_HOME=/data \
    SIMMIS_MACHINES='{:runsc "/opt/gvisor/runsc" :store "/data/machines" :cgroup "/sys/fs/cgroup/machines"}'
VOLUME /data
HEALTHCHECK --start-period=5m --interval=30s CMD ["bash", "-c", "exec 3<>/dev/tcp/127.0.0.1/47295"]
ENTRYPOINT ["/simmis/deploy/start.sh"]
