FROM rust:1.92.0-alpine AS tinyasr
WORKDIR /build
ARG TINYASR_REV=8bdecc4d2bdd3eb53f3c7961372f8b102ea86dd0
RUN apk add --no-cache git musl-dev
RUN git init -q && git remote add origin https://github.com/dkaraush/tinyasr.git \
    && git fetch --depth=1 --filter=blob:none origin "$TINYASR_REV"
RUN git sparse-checkout set --no-cone /Cargo.toml /src/ /LICENSE /LICENSE-EXCEPTION.md \
        /models/en-ru-uk.tzf.gz /models/silero_vad.onnx.gz /models/tinylid.bin.gz \
    && git checkout --detach FETCH_HEAD \
    && gunzip models/*.gz \
    && cp LICENSE LICENSE-EXCEPTION.md models/
COPY scripts/tinyasr/transcribe.rs src/bin/transcribe.rs
RUN cargo test --offline --release --bin transcribe \
    && cargo build --offline --release --bin transcribe \
    && strip target/release/transcribe

FROM eclipse-temurin:21-jre-alpine AS runtime

ARG YT_DLP_VERSION=2026.10.26
ARG CURL_CFFI_VERSION=0.15.0
ARG BGUTIL_YTDLP_POT_PROVIDER_VERSION=1.3.2

WORKDIR /app

RUN apk add --no-cache ca-certificates font-dejavu cpulimit libstdc++ deno=2.7.4-r2 ffmpeg postgresql17-client py3-pip python3 \
    && pip install --no-cache-dir --break-system-packages \
        "yt-dlp[default]==${YT_DLP_VERSION}" \
        "bgutil-ytdlp-pot-provider==${BGUTIL_YTDLP_POT_PROVIDER_VERSION}" \
        "curl-cffi==${CURL_CFFI_VERSION}"

COPY --from=tinyasr /build/models/ /opt/tinyasr/
COPY scripts/tinyasr/LICENSE.silero /opt/tinyasr/
COPY --from=tinyasr /build/target/release/transcribe /usr/local/bin/tinyasr

FROM runtime
COPY .deploy/app.jar app.jar
COPY yt-dlp-plugins yt-dlp-plugins

ENTRYPOINT ["java", "-jar", "/app/app.jar"]
