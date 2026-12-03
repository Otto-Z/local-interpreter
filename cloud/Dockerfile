# Multi-stage Dockerfile for Google Cloud Run deployment.
# Build from repository root:
#   docker build -f cloud/Dockerfile -t local-interpreter-cloud .

FROM rust:1.83-slim-bookworm AS builder
WORKDIR /src
RUN apt-get update && apt-get install -y --no-install-recommends pkg-config ca-certificates && rm -rf /var/lib/apt/lists/*
COPY Cargo.toml Cargo.lock ./
COPY core ./core
COPY cloud ./cloud
RUN cargo build --release --locked -p local-interpreter-cloud

FROM debian:bookworm-slim
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates && rm -rf /var/lib/apt/lists/*
COPY --from=builder /src/target/release/local-interpreter-cloud /usr/local/bin/local-interpreter-cloud
# Do not run the internet-facing server as root.
USER 65532:65532
ENV PORT=8080
EXPOSE 8080
ENTRYPOINT ["/usr/local/bin/local-interpreter-cloud"]
