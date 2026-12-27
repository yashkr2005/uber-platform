// Command gateway is location-gateway: it holds the apps' WebSockets
// (/ws/connect), streams driver locations into Redis, Kafka and the rider's
// app, and pushes core-platform's ride offers and trip updates (gRPC).
//
// Exit codes: 0 after a clean shutdown, 1 when it cannot start or stop
// cleanly, 2 when the configuration is invalid (fix the environment, a
// restart will not help).
package main

import (
	"context"
	"io"
	"log/slog"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"

	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/auth"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/config"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/kafka"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/location"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/logging"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/metrics"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/registry"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/rpc"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/server"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/socket"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/tracing"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/tracking"
)

// lastSend is how long the positions of the last moments get to reach Kafka
// when the pod stops.
const lastSend = 3 * time.Second

func main() {
	// SIGTERM from Kubernetes or docker stop, SIGINT from Ctrl+C.
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGTERM, os.Interrupt)
	go func() {
		<-ctx.Done()
		// Back to the default: a second Ctrl+C kills the process at once
		// instead of waiting for the drain.
		stop()
	}()
	os.Exit(run(ctx, os.Getenv, os.Stdout))
}

// run is main without the process-wide parts, so tests can drive it.
func run(ctx context.Context, getenv func(string) string, out io.Writer) int {
	cfg, err := config.Load(getenv)
	if err != nil {
		// Still one JSON line, so the log pipeline shows why the pod is crash-looping.
		logging.New(out, "location-gateway", "unknown", slog.LevelInfo).
			Error("config_invalid", "error", err)
		return 2
	}
	log := logging.New(out, cfg.ServiceName, cfg.PodName, cfg.LogLevel)
	slog.SetDefault(log) // libraries that log through slog get the same format and masking

	stats := metrics.New()

	// Redis is not needed to start or to be ready: sockets work without it,
	// and the registry writes its entries back once Redis answers again.
	registry.UseLogger(log)
	rpc.UseLogger(log)
	rdb := registry.NewClient(cfg.RedisAddr)
	defer rdb.Close() // deferred first, so it runs last: after the background work below stops
	// Its own connections: a burst of locations must not hold up the registry.
	locationRDB := registry.NewClient(cfg.RedisAddr)
	defer locationRDB.Close()

	// Signing keys and registry entries keep being renewed during the
	// drain, until run returns.
	background, stopBackground := context.WithCancel(context.Background())
	defer stopBackground()
	verifier := auth.NewVerifier(auth.Config{JWKSURL: cfg.JWKSURL, Issuer: cfg.JWTIssuer, Audience: cfg.JWTAudience}, log)
	go verifier.Run(background)
	sockets := registry.New(rdb, registry.Options{Pod: cfg.AdvertiseAddr, Log: log, TTL: cfg.RegistryTTL,
		OnError: stats.RegistryError})
	go sockets.Run(background)

	// Kafka is not needed either: positions wait in memory until it answers.
	positions, err := kafka.New(kafka.Options{Brokers: cfg.KafkaBrokers, Log: log, Metrics: stats})
	if err != nil {
		log.Error("kafka_config_invalid", "error", err)
		return 1
	}
	defer func() { // after the last socket closed
		ctx, cancel := context.WithTimeout(context.Background(), lastSend)
		defer cancel()
		positions.Close(ctx)
	}()

	var hub *socket.Hub // set before the first position arrives
	tracker := tracking.New(tracking.Options{Redis: locationRDB, Pod: cfg.AdvertiseAddr, Log: log, Count: stats.Tracked,
		Deliver: func(riderID string, frame []byte) bool { return hub.SendLive(riderID, frame) }})
	hub = socket.NewHub(socket.Options{
		Verifier: verifier,
		Log:      log,
		Sink: location.NewStore(locationRDB, stats.LocationStored, func(p location.Position) {
			positions.Add(p)
			tracker.Add(p)
		}),
		Registry:       sockets,
		Metrics:        stats,
		MaxConnections: cfg.MaxConnections,

		ReconnectsPerSec: cfg.ReconnectsPerSec,
	})
	go tracker.Run(background)
	stats.Gauge("gateway_ws_connections", "WebSockets open or being opened on this pod.",
		func() float64 { return float64(hub.Count()) })
	stats.Gauge("gateway_ws_connections_max", "WebSockets this pod accepts at most (WS_MAX_CONNECTIONS).",
		func() float64 { return float64(cfg.MaxConnections) })
	stats.Gauge("gateway_signing_keys_loaded", "1 when tokens can be checked, 0 while no signing key is loaded.",
		func() float64 {
			if verifier.Ready() {
				return 1
			}
			return 0
		})
	stats.Gauge("gateway_kafka_waiting", "Driver positions waiting in memory for Kafka.",
		func() float64 { return float64(positions.Waiting()) })
	stats.Gauge("gateway_kafka_behind_seconds", "How long the oldest position that Kafka has not confirmed has been waiting.",
		func() float64 { return positions.Behind().Seconds() })
	tracer, err := tracing.New(cfg.TracesAddr, cfg.ServiceName, cfg.PodName, log)
	if err != nil {
		log.Error("traces_config_invalid", "error", err)
		return 1
	}
	defer func() { // after the last call was answered; whatever does not arrive in time is not worth waiting for
		ctx, cancel := context.WithTimeout(context.Background(), time.Second)
		defer cancel()
		_ = tracer.Close(ctx)
	}()
	srv := server.New(cfg, log, server.Options{
		Routes:     func(mux *http.ServeMux) { mux.Handle("/ws/connect", hub) },
		Ready:      verifier.Ready, // no keys, no logins: stay out of the load balancer
		Metrics:    stats.Handler(),
		OnShutdown: hub.Shutdown, // move every app to another pod
		GRPC: rpc.New(rpc.Options{Token: cfg.GRPCToken, Pod: cfg.PodName, Log: log, Sockets: hub, Tracking: tracker, Tracer: tracer,
			Count: stats.GRPCCall}),
	})
	if err := srv.Listen(); err != nil {
		log.Error("listen_failed", "error", err)
		return 1
	}
	if err := srv.Run(ctx); err != nil {
		log.Error("gateway_stopped_with_error", "error", err)
		return 1
	}
	return 0
}
