FROM eclipse-temurin:21-jre-alpine AS whisper
WORKDIR /build
RUN apk add --no-cache build-base cmake curl linux-headers \
    && curl -fsSL --retry 3 https://codeload.github.com/ggml-org/whisper.cpp/tar.gz/refs/tags/v1.9.6 -o src.tar.gz \
    && echo "7ab15dc88022d2425ad94dcffd8abbf1b6d7018089b4e48d6b40780738e0b445  src.tar.gz" | sha256sum -c - \
    && tar -xzf src.tar.gz --strip-components=1 \
    && cmake -S . -B out -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=OFF -DGGML_NATIVE=OFF -DGGML_OPENMP=OFF -DWHISPER_BUILD_TESTS=OFF \
    && cmake --build out --target whisper-cli -j2 \
    && strip out/bin/whisper-cli
RUN curl -fsSL --retry 3 "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-base-q5_1.bin?download=true" -o base.bin \
    && echo "422f1ae452ade6f30a004d7e5c6a43195e4433bc370bf23fac9cc591f01a8898  base.bin" | sha256sum -c -

# Sherpa's Linux wheels require glibc. Keep that runtime private to the ASR process.
FROM python:3.12-slim-bookworm AS gigaam
WORKDIR /models
COPY scripts/gigaam/download.py /download.py
RUN python /download.py
RUN pip install --no-cache-dir --only-binary=:all: sherpa-onnx==2.0.4 numpy==2.5.5 \
    && mkdir /runtime \
    && cp -L /lib/*-linux-gnu/ld-linux*.so.* /runtime/ \
    && find /usr/local/lib -name '*.so*' -type f -exec ldd {} \; 2>/dev/null \
       | awk '$3 ~ /^\/(usr\/)?lib\// {print $3}' | sort -u | xargs -r cp -L -t /runtime/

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

COPY --from=whisper /build/out/bin/whisper-cli /usr/local/bin/whisper-cli
COPY --from=whisper /build/base.bin /app/whisper-base.bin
COPY --from=gigaam /runtime/ /opt/gigaam/lib/
COPY --from=gigaam /usr/local/lib/ /opt/gigaam/python/lib/
COPY --from=gigaam /usr/local/bin/python3.12 /opt/gigaam/python/bin/python3.12
COPY --from=gigaam /models/ /opt/gigaam/
COPY scripts/gigaam/LICENSE.* scripts/gigaam/transcribe.py /opt/gigaam/
COPY --chmod=755 scripts/gigaam/run /usr/local/bin/gigaam

FROM runtime
COPY .deploy/app.jar app.jar
COPY yt-dlp-plugins yt-dlp-plugins

ENTRYPOINT ["java", "-jar", "/app/app.jar"]
