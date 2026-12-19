// Command gateway is location-gateway: it holds the apps' WebSockets
// (/ws/connect) and will stream driver locations into Redis and Kafka.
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

	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/auth"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/config"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/logging"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/server"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/socket"
)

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

	// Signing keys keep refreshing during the drain, until run returns.
	background, stopBackground := context.WithCancel(context.Background())
	defer stopBackground()
	verifier := auth.NewVerifier(auth.Config{JWKSURL: cfg.JWKSURL, Issuer: cfg.JWTIssuer, Audience: cfg.JWTAudience}, log)
	go verifier.Run(background)

	hub := socket.NewHub(socket.Options{
		Verifier:       verifier,
		Log:            log,
		Sink:           socket.DiscardSink{}, // Day 13: Redis H3 cells (one Lua script per move)
		MaxConnections: cfg.MaxConnections,
	})
	srv := server.New(cfg, log, server.Options{
		Routes:     func(mux *http.ServeMux) { mux.Handle("/ws/connect", hub) },
		Ready:      verifier.Ready, // no keys, no logins: stay out of the load balancer
		OnShutdown: hub.Shutdown,   // close every socket with 1001 "going away"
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
