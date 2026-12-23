# syntax=docker/dockerfile:1
# Playd on a home server (WP16 R6): one static musl binary on an empty base, for linux/amd64 and linux/arm64.
#   docker build -f docker/rust/Dockerfile -t playd .            (from the repository root; the context is filtered by
#                                                                 docker/rust/Dockerfile.dockerignore)
# compose.yaml builds and runs it. User 10001, /data and /keys volumes, port 8473, entry point `playd`, command `serve`:
# the same as the Kotlin image it replaced (removed after R8), so a home server's volumes carry over.
#
# Both architectures are cross-compiled on the builder's own platform (no QEMU): zig is the C compiler for SQLite, ring and
# zlib (docker/rust/zig-cc) and rustc's own lld links against the musl libc the Rust targets ship (docker/rust/build.sh).
# Node runs the TypeScript compiler for the report's page scripts (playd-core's build.rs); none of it reaches the image.

FROM --platform=$BUILDPLATFORM node:22-trixie-slim AS node

FROM --platform=$BUILDPLATFORM rust:1.100.0-slim-trixie AS build
ARG BUILDARCH
ARG TARGETARCH
# zig 0.15.2 for the builder's architecture, checked against ziglang.org/download/index.json.
ARG ZIG_VERSION=0.15.2
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates curl xz-utils && rm -rf /var/lib/apt/lists/* \
 && case "$BUILDARCH" in \
      amd64) zarch=x86_64; sum=02aa270f183da276e5b5920b1dac44a63f1a49e55050ebde3aecc9eb82f93239 ;; \
      arm64) zarch=aarch64; sum=958ed7d1e00d0ea76590d27666efbf7a932281b3d7ba0c6b01b0ff26498f667f ;; \
      *) echo "no zig for build architecture $BUILDARCH" >&2; exit 1 ;; \
    esac \
 && curl -fsSL -o /tmp/zig.tar.xz "https://ziglang.org/download/$ZIG_VERSION/zig-$zarch-linux-$ZIG_VERSION.tar.xz" \
 && echo "$sum  /tmp/zig.tar.xz" | sha256sum -c - \
 && mkdir /opt/zig && tar -xJf /tmp/zig.tar.xz -C /opt/zig --strip-components=1 && rm /tmp/zig.tar.xz
COPY --from=node /usr/local/bin/node /usr/local/bin/node
COPY --from=node /usr/local/lib/node_modules /usr/local/lib/node_modules
RUN ln -s ../lib/node_modules/npm/bin/npm-cli.js /usr/local/bin/npm
# The image's toolchain is rust-toolchain.toml's; naming it skips that file's rustfmt and clippy, which the build doesn't use.
ENV PATH=/opt/zig:$PATH RUSTUP_TOOLCHAIN=1.100.0
RUN rustup target add x86_64-unknown-linux-musl aarch64-unknown-linux-musl
WORKDIR /src
COPY brand/ brand/
COPY android/app/src/main/res/values/colors.xml android/app/src/main/res/values/colors.xml
COPY android/app/src/main/res/values-night/colors.xml android/app/src/main/res/values-night/colors.xml
COPY docker/rust/ docker/rust/
COPY rust/ rust/
RUN --mount=type=cache,target=/usr/local/cargo/registry \
    --mount=type=cache,target=/src/rust/target,id=playd-rust-target-$TARGETARCH \
    docker/rust/build.sh "$TARGETARCH" \
 && case "$TARGETARCH" in amd64) t=x86_64 ;; arm64) t=aarch64 ;; esac \
 && mkdir -p /out/data /out/keys /out/tmp \
 && cp "rust/target/$t-unknown-linux-musl/release/playd" /out/playd \
 && chmod 700 /out/keys && chmod 1777 /out/tmp

# Nothing but the binary: TLS roots (webpki-roots) and time zones (jiff's bundled tzdb) are inside it, and Docker
# provides /dev/urandom and /proc. /tmp is there for anything that wants one (SQLite keeps its temp store in memory).
FROM scratch
COPY --from=build /out/playd /usr/local/bin/playd
COPY --from=build --chown=10001:10001 /out/data /data
COPY --from=build --chown=10001:10001 /out/keys /keys
COPY --from=build /out/tmp /tmp
ENV PATH=/usr/local/bin PLAYD_DATA=/data
USER 10001:10001
# The play data, and the secrets key kept apart from it (a copy of /data alone holds no readable secret).
VOLUME ["/data", "/keys"]
EXPOSE 8473
ENTRYPOINT ["playd"]
CMD ["serve"]
