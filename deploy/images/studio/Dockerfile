# Optional tools for making media in a room. See doc/deploy.md.
FROM debian:trixie-slim
LABEL org.opencontainers.image.title="Studio" \
      org.opencontainers.image.description="Blender, FFmpeg, ImageMagick and Python" \
      is.simm.commands="blender ffmpeg ffprobe convert identify"
# Blender's glTF exporter imports NumPy even for meshes without textures.
RUN apt-get update && apt-get install -y --no-install-recommends \
      blender ca-certificates ffmpeg fonts-dejavu-core imagemagick python3 python3-numpy \
    && rm -rf /var/lib/apt/lists/*
# Fail the build if the room could start Blender but could not export a scene.
RUN blender -b -t 2 --factory-startup --python-exit-code 1 --python-expr \
      "import bpy; bpy.ops.export_scene.gltf(filepath='/tmp/check.glb')" \
    && test -s /tmp/check.glb && rm /tmp/check.glb
