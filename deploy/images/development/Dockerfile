# What agents find in a room with this image: Python, Node, Java, Clojure, a C compiler and common tools.
# ./deploy/add-image.sh development   builds it and gives it to the server, see doc/deploy.md
FROM node:22-trixie-slim AS node

FROM clojure:temurin-25-tools-deps-trixie-slim
LABEL org.opencontainers.image.title="Development" \
      org.opencontainers.image.description="Python, Node.js, Clojure, Java and a C compiler"
RUN apt-get update && apt-get install -y --no-install-recommends \
      build-essential ca-certificates curl git pkg-config procps python3 python3-pip python3-pytest python3-venv ripgrep unzip \
    && rm -rf /var/lib/apt/lists/*
COPY --from=node /usr/local/bin/node /usr/bin/node
COPY --from=node /usr/local/lib/node_modules/npm /usr/lib/node_modules/npm
RUN ln -s ../lib/node_modules/npm/bin/npm-cli.js /usr/bin/npm && ln -s ../lib/node_modules/npm/bin/npx-cli.js /usr/bin/npx

ARG BABASHKA=1.13.233
ARG BABASHKA_SHA256_amd64=a0ec82656c95cef33926cc462a672035f2b4a505522d2db0fa887e8f03f6703f
ARG BABASHKA_SHA256_arm64=7e9769a77cac5766730590bfa82a7e5fd77bd26e47daa3ef49f642fcc963b152
ARG CLOJURE_MCP_LIGHT=aa29071c5932f5e79210d391d7397249f1435e82
RUN set -e; case "$(dpkg --print-architecture)" in \
      amd64) arch=amd64 sum=$BABASHKA_SHA256_amd64 ;; \
      arm64) arch=aarch64 sum=$BABASHKA_SHA256_arm64 ;; esac; \
    curl -fsSLo /tmp/bb.tar.gz "https://github.com/babashka/babashka/releases/download/v$BABASHKA/babashka-$BABASHKA-linux-$arch-static.tar.gz"; \
    echo "$sum  /tmp/bb.tar.gz" | sha256sum -c -; tar -xzf /tmp/bb.tar.gz -C /usr/local/bin bb; rm /tmp/bb.tar.gz
# Evaluates in a running nREPL server from the shell: https://github.com/bhauman/clojure-mcp-light
# Its libraries are in the jar, so it needs no network to start.
RUN set -e; git init -q /tmp/light; cd /tmp/light; \
    git fetch -q --depth 1 https://github.com/bhauman/clojure-mcp-light "$CLOJURE_MCP_LIGHT"; git checkout -q FETCH_HEAD; \
    grep -rl '^(babashka.deps/add-deps' src | xargs sed -i '/^(babashka.deps\/add-deps/d'; \
    bb uberjar /usr/local/lib/clj-nrepl-eval.jar -m clojure-mcp-light.nrepl-eval; \
    printf '#!/bin/sh\nexec bb /usr/local/lib/clj-nrepl-eval.jar "$@"\n' >/usr/local/bin/clj-nrepl-eval; chmod +x /usr/local/bin/clj-nrepl-eval; \
    rm -rf /tmp/light /root/.m2 /root/.gitlibs

# Java looks for the home of its user here, and not in HOME. Programs run as nobody.
RUN usermod -d /home/programs nobody && install -d -o nobody -g nogroup /home/programs /home/programs/.m2 /home/programs/.clojure
COPY --chown=nobody:nogroup settings.xml /home/programs/.m2/settings.xml
COPY --chown=nobody:nogroup deps.edn /home/programs/.clojure/deps.edn
ENV CLJ_CONFIG=/home/programs/.clojure CLOJURE_CLI_ALLOW_HTTP_REPO=true GITLIBS=/home/programs/.gitlibs
