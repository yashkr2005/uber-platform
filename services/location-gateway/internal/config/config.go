// Package config reads the gateway's settings from environment variables
// (twelve-factor): the same image runs locally, in staging and in Kubernetes,
// and only the environment changes.
//
// Every value is checked at startup. A typo such as LOG_LEVEL=inf or
// WS_PORT=80800 stops the process with a clear message instead of silently
// falling back to a default nobody chose.
package config

import (
	"errors"
	"fmt"
	"log/slog"
	"os"
	"strconv"
	"strings"
	"time"
)

// Config holds every setting. Fields are added on the day that uses them.
type Config struct {
	ServiceName string
	// PodName identifies this process in logs: the Kubernetes pod name (set
	// POD_NAME from the downward API), else the hostname.
	PodName string
	// WSPort serves the apps (WebSockets under /ws/), through Envoy only.
	WSPort int
	// AdminPort serves /healthz and /readyz for Kubernetes probes. Envoy never
	// routes to it, like core-platform's management port 8081.
	AdminPort int
	LogLevel  slog.Level
	// DrainDelay: after SIGTERM, how long the pod keeps serving while reporting
	// "not ready", so load balancers stop sending new connections before the
	// listeners close.
	DrainDelay time.Duration
	// ShutdownTimeout: after the drain, how long in-flight work may take.
	// Kubernetes' terminationGracePeriodSeconds must cover both.
	ShutdownTimeout time.Duration
}

// Load reads the settings through getenv (os.Getenv in main, a map in tests).
func Load(getenv func(string) string) (Config, error) {
	r := reader{getenv: getenv}
	cfg := Config{
		ServiceName:     r.str("SERVICE_NAME", "location-gateway"),
		PodName:         r.str("POD_NAME", hostname()),
		WSPort:          r.port("WS_PORT", 8090),
		AdminPort:       r.port("ADMIN_PORT", 8091),
		LogLevel:        r.level("LOG_LEVEL", slog.LevelInfo),
		DrainDelay:      r.duration("DRAIN_DELAY", 5*time.Second, 0, time.Minute),
		ShutdownTimeout: r.duration("SHUTDOWN_TIMEOUT", 30*time.Second, time.Second, 10*time.Minute),
	}
	if cfg.WSPort != 0 && cfg.WSPort == cfg.AdminPort {
		r.fail("WS_PORT and ADMIN_PORT must differ (both %d)", cfg.WSPort)
	}
	return cfg, errors.Join(r.errs...)
}

func hostname() string {
	if h, err := os.Hostname(); err == nil && h != "" {
		return h
	}
	return "location-gateway"
}

// reader collects every problem, so one start reports all of them at once.
type reader struct {
	getenv func(string) string
	errs   []error
}

func (r *reader) fail(format string, args ...any) {
	r.errs = append(r.errs, fmt.Errorf(format, args...))
}

func (r *reader) str(key, fallback string) string {
	if v := strings.TrimSpace(r.getenv(key)); v != "" {
		return v
	}
	return fallback
}

// port accepts 0 (any free port, used by tests) to 65535.
func (r *reader) port(key string, fallback int) int {
	v := strings.TrimSpace(r.getenv(key))
	if v == "" {
		return fallback
	}
	n, err := strconv.Atoi(v)
	if err != nil || n < 0 || n > 65535 {
		r.fail("%s=%q is not a port (0-65535)", key, v)
		return fallback
	}
	return n
}

func (r *reader) level(key string, fallback slog.Level) slog.Level {
	v := strings.TrimSpace(r.getenv(key))
	if v == "" {
		return fallback
	}
	var level slog.Level
	if err := level.UnmarshalText([]byte(v)); err != nil {
		r.fail("%s=%q is not a log level (debug, info, warn, error)", key, v)
		return fallback
	}
	return level
}

func (r *reader) duration(key string, fallback, minimum, maximum time.Duration) time.Duration {
	v := strings.TrimSpace(r.getenv(key))
	if v == "" {
		return fallback
	}
	d, err := time.ParseDuration(v)
	if err != nil || d < minimum || d > maximum {
		r.fail("%s=%q must be a duration between %s and %s (e.g. 5s)", key, v, minimum, maximum)
		return fallback
	}
	return d
}
