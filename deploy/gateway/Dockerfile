# switchboard-gateway, CPU variant. Build:  docker build -f deploy/gateway/Dockerfile -t switchboard-gateway .
# The CUDA variant is Dockerfile.cuda. Speech models are downloaded at install time (scripts/fetch-models.sh).
FROM python:3.12-slim
RUN apt-get update && apt-get install -y --no-install-recommends ffmpeg libopus0 libvpx-dev curl ca-certificates bzip2 && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY gateway/ /app/gateway/
COPY scripts/fetch-models.sh /app/scripts/
RUN pip install --no-cache-dir "/app/gateway[speech]" && sh /app/scripts/fetch-models.sh /models
ENV SB_STATE_DIR=/state
VOLUME /state
EXPOSE 8765
ENTRYPOINT ["switchboard-gateway", "-c", "/etc/switchboard/gateway.toml"]
CMD ["run"]
