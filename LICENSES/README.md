# Licensing and attribution

Copyright (c) 2024-2026 Christian Weilbach and contributors.

Simmis is licensed under the [Apache License, Version 2.0](../LICENSE).
Material carried over from the MIT-licensed Simmis codebase through
`efdc4106` remains available under the [original MIT terms](MIT.txt).
Include that notice when redistributing copies or substantial portions
of that material.

## Bundled material

- Campaign example — Copyright 2026 Christian Weilbach, org.replikativ
- Room template — Copyright 2026 Christian Weilbach

| Material | Source and changes | License |
|---|---|---|
| [Room template](../starter/is/simm/starter/dvergr-sandbox.edn) | Selected files from [dvergr-sandbox](https://github.com/replikativ/dvergr-sandbox/tree/54a45e0b7e22f5ce99ae4546f46bb8bee1ffaa12). The bundle includes the original license. On installation, Simmis adds document IDs to Markdown and a note to the two introductory files. Each room records the changes in `code/starter-provenance.edn`. | [Apache 2.0](../LICENSE) |
| [System calls of the container](../deploy/seccomp.json) | The default profile of [Docker](https://github.com/moby/profiles/blob/main/seccomp/default.json), with `pivot_root` allowed. | [Apache 2.0](../LICENSE) |
| Speech of calls, loaded by [its program](../deploy/meet/speech/server.py) and not part of this repository | [Parakeet Ultra](https://huggingface.co/moondream/parakeet-ultra) by Moondream, made from NVIDIA's Parakeet TDT 0.6B v3, [converted](https://huggingface.co/handy-computer/parakeet-ultra-gguf) for transcribe.cpp. | [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/) |
| Detector of speech, loaded in the same way | [Silero VAD](https://github.com/snakers4/silero-vad) 6.2, [converted](https://huggingface.co/handy-computer/silero-vad-v6.2-gguf) for transcribe.cpp. | MIT |
| [Desktop fonts](../desktop/fonts/) | Space Grotesk and IBM Plex Sans, Latin variable fonts distributed by Fontsource. | [SIL Open Font License 1.1](../desktop/fonts/LICENSE.txt) |
