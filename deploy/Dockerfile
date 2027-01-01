# Simmis with gVisor, see doc/deploy.md
# On x86-64 it has simVisor, our fork of gVisor, which saves only the memory that changed and lets copies of
# programs share the rest: https://github.com/replikativ/simvisor/blob/simvisor/SIMVISOR.md
# --build-arg GVISOR_BUILD=official takes the release that the fork is made from, as ARM64 always does.

FROM node:22-trixie-slim AS node

FROM debian:trixie-slim AS gvisor
ARG GVISOR=20261231.0
ARG GVISOR_BUILD=fork
ARG FORK=release-20261231.0-simvisor.1
ARG FORK_SHA256=c8e88186590d748c851b1baf80aa70376a57222bbb37eb1c34a292d46e835d6b
ARG GVISOR_SHA512_amd64=e3005150a9362e27e645fd2c9786c98bf7e571a6d3d1d2a85ab902a2d4f25bef1cbb80e56cf8b55ef7c874a5995110bfeb8b563add29ace78d6c7320b78969c0
ARG GVISOR_SHA512_arm64=889e0e3c95a796b5d86cc2283732fefd49c9d07b9885169ec7e5edaa54bb326f0d72f69275e6e48809c05f57af16dc4f75c3f1afd0fa50e4a43ad74473f49158
RUN apt-get update && apt-get install -y --no-install-recommends bzip2 ca-certificates curl
RUN set -e; strip=0; official=https://storage.googleapis.com/gvisor/releases/release/$GVISOR; \
    case "$(dpkg --print-architecture)-$GVISOR_BUILD" in \
      amd64-fork) url=https://github.com/replikativ/simvisor/releases/download/$FORK/$FORK-linux-x86_64.tar.gz check=sha256sum sum=$FORK_SHA256 strip=1 ;; \
      amd64-official) url=$official/x86_64/gvisor.tar.bz2 check=sha512sum sum=$GVISOR_SHA512_amd64 ;; \
      arm64-*) url=$official/aarch64/gvisor.tar.bz2 check=sha512sum sum=$GVISOR_SHA512_arm64 ;; \
      *) echo "There is no such gVisor for this processor" >&2; exit 1 ;; esac; \
    curl -fsSLo /gvisor.tar "$url"; echo "$sum  /gvisor.tar" | $check -c -; \
    mkdir /opt/gvisor; tar -xf /gvisor.tar -C /opt/gvisor --strip-components=$strip; chown -R root:root /opt/gvisor; chmod -R a+rX,go-w /opt/gvisor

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
RUN cd desktop && clojure -P -M:server:machines && clojure -P -M:server:machines:diagnostics
# Root of the container has other users than the server, see start.sh. Settings and logins of tools go to /data.
RUN chmod -R a+rX /root
ENV CLJ_CONFIG=/root/.clojure CODEX_HOME=/data/codex CLAUDE_CONFIG_DIR=/data/claude XDG_STATE_HOME=/data

FROM simmis AS client
RUN cd desktop && clojure -P -M:build
COPY desktop/package.json desktop/package-lock.json desktop/
RUN npm ci --prefix desktop
COPY . .
RUN ./scripts/build.sh release

# Clojure would compile the libraries at every start, for more than a minute
FROM simmis AS libraries
COPY sheet sheet
COPY starter starter
COPY runtime runtime
COPY desktop desktop
COPY scripts/compile-libraries.sh scripts/
RUN ./scripts/compile-libraries.sh /opt/libraries server && chmod -R a+rX /opt/libraries

FROM simmis AS dev
RUN cd desktop && clojure -P -M:build && clojure -P -M:server:test:dev:machines && clojure -P -M:server:test:dev:machines:diagnostics && chmod -R a+rX /root
COPY desktop/package.json desktop/package-lock.json desktop/
RUN npm ci --prefix desktop
COPY --from=gvisor /opt/gvisor /opt/gvisor
COPY . .
RUN cd desktop && clojure -P -M:build && clojure -P -M:server:test:dev:machines && clojure -P -M:server:test:dev:machines:diagnostics
VOLUME /data
ENTRYPOINT ["/simmis/deploy/start.sh"]

FROM simmis
COPY --from=gvisor /opt/gvisor /opt/gvisor
COPY --from=libraries /opt/libraries /opt/libraries
ENV CLJ_CONFIG=/opt/libraries
COPY . .
# The files that say what to load are newer now, so note again what follows from them
RUN cd desktop && clojure -P -M:server:machines && clojure -P -M:server:machines:diagnostics
COPY --from=client /simmis/desktop/target desktop/target
VOLUME /data
HEALTHCHECK --start-period=5m --interval=30s --timeout=5s CMD ["sh", "-c", "exec curl -sf -o /dev/null http://127.0.0.1:${SIMMIS_DESKTOP_PORT:-47295}/health/live"]
ENTRYPOINT ["/simmis/deploy/start.sh"]
