# =============================================================================
# The image of location-gateway: one program of its own, without a system around it. No
# shell, no libraries, no tools. Runs as a user without rights (65532) and with a
# read-only disk.
#
#   docker build -f services/location-gateway/Dockerfile -t uber/location-gateway .   (make images)
# =============================================================================
FROM golang:1.27.5-trixie@sha256:0927a69e8e51ee2a7c8a9eebd81faf0dc9b363f3192a7e84f8c9b41635565f3c AS build
WORKDIR /src
ENV GOTOOLCHAIN=local
COPY services/location-gateway/go.mod services/location-gateway/go.sum ./
RUN --mount=type=cache,target=/go/pkg/mod go mod download
COPY services/location-gateway ./
# H3 (the hexagons) is written in C, so the C library is linked in as a whole. Names are
# looked up and users read by Go itself: those parts of the C library cannot be linked in.
RUN --mount=type=cache,target=/go/pkg/mod --mount=type=cache,target=/root/.cache/go-build \
    go build -trimpath -tags netgo,osusergo -ldflags '-s -w -linkmode external -extldflags "-static"' -o /gateway ./cmd/gateway

FROM gcr.io/distroless/static-debian13:nonroot@sha256:8ce6dd87e9823c5b48dcfb2c8604714ccb351ce59607327bcc4957448da279b5
COPY --from=build /gateway /gateway
USER 65532:65532
EXPOSE 8090 8091 9090
HEALTHCHECK --interval=30s --timeout=3s --start-period=30s --start-interval=2s --retries=3 CMD ["/gateway", "healthcheck"]
ENTRYPOINT ["/gateway"]
