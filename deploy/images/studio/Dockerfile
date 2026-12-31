# Bloodshot's character solver uses this compiler and matching standard library.
FROM debian:trixie-slim AS blood
ARG BLOOD=0.0.23
ARG BLOOD_SHA256_amd64=22bc7b4896607dfc0d69dab91db54416b94367b81646e77d12054f682866ec9a
ARG BLOOD_SHA256_arm64=d91624e00ac7560d213b17b6e0e44bd147710971a15a4fbd6985bf6efb506d7e
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates curl
RUN set -eu; case "$(dpkg --print-architecture)" in \
      amd64) arch=x86_64 sum=$BLOOD_SHA256_amd64 ;; \
      arm64) arch=arm64 sum=$BLOOD_SHA256_arm64 ;; \
      *) echo "No Blood release for this architecture" >&2; exit 1 ;; esac; \
    curl -fsSL --retry 3 -o /tmp/blood.tar.gz "https://github.com/anomalyco/blood/releases/download/v$BLOOD/blood-$BLOOD-linux-$arch.tar.gz"; \
    echo "$sum  /tmp/blood.tar.gz" | sha256sum -c -; \
    mkdir /opt/blood; tar -xzf /tmp/blood.tar.gz --no-same-owner -C /opt/blood; \
    chmod -R a+rX,go-w /opt/blood

# Optional tools for making media in a room. See doc/deploy.md.
FROM debian:trixie-slim
# Blender's glTF exporter imports NumPy even for meshes without textures.
RUN apt-get update && apt-get install -y --no-install-recommends \
      blender ca-certificates ffmpeg fonts-dejavu-core imagemagick python3 python3-numpy \
    && rm -rf /var/lib/apt/lists/*
# Fail the build if the room could start Blender but could not export a scene.
RUN blender -b -t 2 --factory-startup --python-exit-code 1 --python-expr \
      "import bpy; bpy.ops.export_scene.gltf(filepath='/tmp/check.glb')" \
    && test -s /tmp/check.glb && rm /tmp/check.glb

# Clang links native programs. Keep the prebuilt standard library beside the compiler.
RUN apt-get update && apt-get install -y --no-install-recommends clang libc6-dev \
    && rm -rf /var/lib/apt/lists/*
COPY --from=blood /opt/blood /opt/blood
RUN ln -s /opt/blood/blood /usr/local/bin/blood
LABEL org.opencontainers.image.title="Studio" \
      org.opencontainers.image.description="Blender, Blood, FFmpeg, ImageMagick and Python" \
      is.simm.commands="blender blood clang ffmpeg ffprobe convert identify"
# Check the complete edit and run path as the user of room programs.
USER nobody
RUN set -eu; HOME=$(mktemp -d); export HOME; cd "$HOME"; blood new workshop; cd workshop; \
    blood check; blood test; blood run --dev > greeting; grep -Fx "hello from workshop" greeting; \
    cd /; rm -rf "$HOME"
USER root
