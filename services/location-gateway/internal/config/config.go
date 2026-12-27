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
	"net"
	"net/url"
	"os"
	"strconv"
	"strings"
	"time"

	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/logging"
	"github.com/yashkr2005/uber-platform/services/location-gateway/internal/socket"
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
	// Kubernetes' terminationGracePeriodSeconds must cover both, and 3 s for
	// the last positions to reach Kafka.
	ShutdownTimeout time.Duration

	// JWKSURL is core-platform's public signing keys. Access tokens are
	// checked against them, with this issuer and audience (as Envoy does).
	JWKSURL     string
	JWTIssuer   string
	JWTAudience string
	// MaxConnections caps the WebSockets one pod holds; above it the
	// handshake gets 503 and Envoy's next attempt picks another pod. They must
	// fit into the pod's memory (see checkMemory).
	MaxConnections int
	// MemoryLimit is what the container may use, in bytes; 0: no limit.
	MemoryLimit int64
	// ReconnectsPerSec: how many apps per second a stopping pod sends to the
	// other pods, which must take them on top of their own work. A full pod
	// has to be empty within ShutdownTimeout.
	ReconnectsPerSec int

	// TLSDir holds the gateway's certificate and key and the certificate of our
	// authority (tls.crt, tls.key, ca.crt). Every connection inside the network
	// is encrypted with them; there is no setting to do without.
	TLSDir string

	// RedisAddr is the Redis holding the socket registry (host:port), and the
	// login there. Its rights: infra/redis/users.acl.
	RedisAddr     string
	RedisUser     string
	RedisPassword logging.Secret
	// KafkaBrokers are the brokers to ask first (host:port, comma-separated);
	// they name all the others.
	KafkaBrokers []string
	// GRPCPort serves core-platform's calls (internal/rpc). Envoy never routes
	// to it.
	GRPCPort int
	// GRPCToken is the secret core-platform presents on every call.
	GRPCToken logging.Secret
	// GRPCTokenBefore is accepted too while the token is being changed: first
	// the gateways learn the new one, then core-platform uses it.
	GRPCTokenBefore logging.Secret
	// AdvertiseAddr is where other services reach GRPCPort on this pod
	// (host:port), written into the socket registry.
	// In Kubernetes: GRPC_ADVERTISE_ADDR=$(POD_IP):9090.
	AdvertiseAddr string
	// RegistryTTL is how long a socket's registry entry outlives its pod's
	// last renewal (renewed every third of it): how long a crashed pod's
	// drivers still look online, against one Redis write per socket per
	// renewal.
	RegistryTTL time.Duration

	// TracesAddr is where spans go (host:port, OTLP over gRPC). Empty: nowhere.
	TracesAddr string
}

// Load reads the settings through getenv (os.Getenv in main, a map in tests).
func Load(getenv func(string) string) (Config, error) {
	r := reader{getenv: getenv}
	cfg := Config{
		ServiceName:      r.str("SERVICE_NAME", "location-gateway"),
		PodName:          r.str("POD_NAME", hostname()),
		WSPort:           r.port("WS_PORT", 8090),
		AdminPort:        r.port("ADMIN_PORT", 8091),
		LogLevel:         r.level("LOG_LEVEL", slog.LevelInfo),
		DrainDelay:       r.duration("DRAIN_DELAY", 5*time.Second, 0, time.Minute),
		ShutdownTimeout:  r.duration("SHUTDOWN_TIMEOUT", 30*time.Second, time.Second, 10*time.Minute),
		JWKSURL:          r.url("JWKS_URL", "https://core-platform:8080/.well-known/jwks.json"),
		JWTIssuer:        r.str("JWT_ISSUER", "uber-platform"),
		JWTAudience:      r.str("JWT_AUDIENCE", "uber-apps"),
		MaxConnections:   r.number("WS_MAX_CONNECTIONS", 20000, 1, 1_000_000),
		ReconnectsPerSec: r.number("WS_RECONNECTS_PER_SECOND", 1000, 1, 100_000),
		TLSDir:           r.str("TLS_DIR", "/tls"),
		RedisAddr:        r.hostPort("REDIS_ADDR", "redis:6379"),
		RedisUser:        r.str("REDIS_USER", "gateway"),
		RedisPassword:    r.secret("REDIS_PASSWORD"),
		KafkaBrokers:     r.hostPorts("KAFKA_BROKERS", "kafka:29092"),
		GRPCPort:         r.port("GRPC_PORT", 9090),
		GRPCToken:        r.secret("GATEWAY_GRPC_TOKEN"),
		GRPCTokenBefore:  r.optionalSecret("GATEWAY_GRPC_TOKEN_BEFORE"),
		AdvertiseAddr:    r.hostPort("GRPC_ADVERTISE_ADDR", net.JoinHostPort(hostname(), "9090")),
		RegistryTTL:      r.duration("WS_REGISTRY_TTL", time.Minute, 3*time.Second, 10*time.Minute),
		TracesAddr:       r.hostPort("OTLP_TRACES_ADDR", ""),
	}
	if full := time.Duration(cfg.MaxConnections) * time.Second / time.Duration(cfg.ReconnectsPerSec); full+socket.ShutdownReserve > cfg.ShutdownTimeout {
		r.fail("SHUTDOWN_TIMEOUT (%s) is too short: %d sockets at WS_RECONNECTS_PER_SECOND=%d need %s and %s for the last ones",
			cfg.ShutdownTimeout, cfg.MaxConnections, cfg.ReconnectsPerSec, full.Round(time.Second), socket.ShutdownReserve)
	}
	cfg.MemoryLimit = containerMemory()
	r.checkMemory(cfg.MaxConnections, cfg.MemoryLimit)
	ports := map[int]string{}
	for _, p := range []struct {
		name string
		port int
	}{{"WS_PORT", cfg.WSPort}, {"ADMIN_PORT", cfg.AdminPort}, {"GRPC_PORT", cfg.GRPCPort}} {
		if other, taken := ports[p.port]; taken && p.port != 0 {
			r.fail("%s and %s must differ (both %d)", other, p.name, p.port)
		}
		ports[p.port] = p.name
	}
	return cfg, errors.Join(r.errs...)
}

// What a full pod needs, measured with 10,000 phones (make load-test).
const (
	memoryForItself = 48 << 20
	memoryPerSocket = 48 << 10
)

// checkMemory refuses a limit of sockets that the container has no room for.
// Linux kills a pod that wants more than its limit, and with it every socket it
// holds; those phones go to the other pods, which then die of the same. A pod
// that is full says so instead, and the next phone goes elsewhere.
func (r *reader) checkMemory(sockets int, limit int64) {
	if need := memoryForItself + int64(sockets)*memoryPerSocket; limit > 0 && need > limit {
		r.fail("WS_MAX_CONNECTIONS=%d needs %d MB of memory and this container may use %d MB, enough for %d",
			sockets, need>>20, limit>>20, max(0, (limit-memoryForItself)/memoryPerSocket))
	}
}

// containerMemory asks Linux what this container may use (cgroup v2: Docker and
// Kubernetes write the limit there). 0 without a limit and outside a container.
var containerMemory = func() int64 {
	text, err := os.ReadFile("/sys/fs/cgroup/memory.max")
	if err != nil {
		return 0
	}
	limit, err := strconv.ParseInt(strings.TrimSpace(string(text)), 10, 64)
	if err != nil { // "max"
		return 0
	}
	return limit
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

// secret has no default: a service that starts without one is open to anybody.
// The message never shows the value.
func (r *reader) secret(key string) logging.Secret {
	v := strings.TrimSpace(r.getenv(key))
	if len(v) < minSecretLength {
		r.fail("%s must have at least %d characters (locally: make env creates it)", key, minSecretLength)
	}
	return logging.Secret(v)
}

const minSecretLength = 32

func (r *reader) optionalSecret(key string) logging.Secret {
	if strings.TrimSpace(r.getenv(key)) == "" {
		return ""
	}
	return r.secret(key)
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

func (r *reader) number(key string, fallback, minimum, maximum int) int {
	v := strings.TrimSpace(r.getenv(key))
	if v == "" {
		return fallback
	}
	n, err := strconv.Atoi(v)
	if err != nil || n < minimum || n > maximum {
		r.fail("%s=%q must be a whole number between %d and %d", key, v, minimum, maximum)
		return fallback
	}
	return n
}

// url accepts only absolute https URLs: over plain http, anybody in between
// could hand us keys of their own and sign tokens for every user.
func (r *reader) url(key, fallback string) string {
	v := strings.TrimSpace(r.getenv(key))
	if v == "" {
		return fallback
	}
	u, err := url.Parse(v)
	if err != nil || u.Scheme != "https" || u.Host == "" {
		r.fail("%s=%q must be an https:// URL", key, v)
		return fallback
	}
	return v
}

// hostPort accepts "host:port" with a port from 1 to 65535.
func (r *reader) hostPort(key, fallback string) string {
	v := strings.TrimSpace(r.getenv(key))
	if v == "" {
		return fallback
	}
	if !isHostPort(v) {
		r.fail("%s=%q must be host:port (e.g. redis:6379)", key, v)
		return fallback
	}
	return v
}

// hostPorts accepts a comma-separated list of "host:port".
func (r *reader) hostPorts(key, fallback string) []string {
	list := strings.Split(r.str(key, fallback), ",")
	for i, v := range list {
		list[i] = strings.TrimSpace(v)
		if !isHostPort(list[i]) {
			r.fail("%s=%q must be a list of host:port (e.g. kafka-1:9092,kafka-2:9092)", key, r.getenv(key))
			return strings.Split(fallback, ",")
		}
	}
	return list
}

func isHostPort(v string) bool {
	host, port, err := net.SplitHostPort(v)
	n, perr := strconv.Atoi(port)
	return err == nil && host != "" && perr == nil && n >= 1 && n <= 65535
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
