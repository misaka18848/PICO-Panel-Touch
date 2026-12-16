# Third-party notices

- **LSPosed API** (`java/libs/api-82.jar`) — GPL-3.0.
  https://github.com/LSPosed/LSPosed
  The module as a whole is distributed under GPL-3.0 for this reason.

- **Zygisk API header** (`jni/zygisk.hpp`) — vendored verbatim from
  `topjohnwu/zygisk-module-sample` (Magisk), ISC-style permissive license,
  Copyright 2022-2023 John "topjohnwu" Wu. The header text is retained in
  `jni/zygisk.hpp`.
  https://github.com/topjohnwu/zygisk-module-sample

- **Zygisk** module interface from Magisk (GPL-3.0).

## Not included in the source repository

- PICO system binaries/libraries are not redistributed in the source
  repository. The module hooks the XRShell/SystemExt libraries already present
  on a PICO 4 running PICO OS 5.13.7; compile your own binaries with the build
  scripts.
