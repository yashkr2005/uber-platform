package config

import (
	"log/slog"
	"net"
	"reflect"
	"slices"
	"strings"
	"testing"
	"time"
)

const token = "0123456789abcdef0123456789abcdef"

// env is an environment with these values, and the two secrets the gateway needs.
func env(values map[string]string) func(string) string {
	return func(key string) string {
		if v, set := values[key]; set || (key != "GATEWAY_GRPC_TOKEN" && key != "REDIS_PASSWORD") {
			return v
		}
		return token
	}
}

func TestDefaults(t *testing.T) {
	cfg, err := Load(env(map[string]string{"POD_NAME": "gw-1"}))
	if err != nil {
		t.Fatal(err)
	}
	want := Config{
		ServiceName: "location-gateway", PodName: "gw-1", WSPort: 8090, AdminPort: 8091,
		LogLevel: slog.LevelInfo, DrainDelay: 5 * time.Second, ShutdownTimeout: 30 * time.Second,
		JWKSURL: "https://core-platform:8080/.well-known/jwks.json", JWTIssuer: "uber-platform",
		JWTAudience: "uber-apps", MaxConnections: 20000, ReconnectsPerSec: 1000,
		TLSDir: "/tls", RedisUser: "gateway", RedisPassword: token,
		RedisAddr: "redis:6379", KafkaBrokers: []string{"kafka:29092"}, RegistryTTL: time.Minute,
		GRPCPort: 9090, GRPCToken: token, AdvertiseAddr: net.JoinHostPort(hostname(), "9090"),
	}
	if !reflect.DeepEqual(cfg, want) {
		t.Fatalf("got %+v, want %+v", cfg, want)
	}
}

func TestPodNameFallsBackToTheHostname(t *testing.T) {
	cfg, err := Load(env(nil))
	if err != nil {
		t.Fatal(err)
	}
	if cfg.PodName == "" {
		t.Fatal("PodName is empty")
	}
}

func TestEveryValueCanBeSet(t *testing.T) {
	cfg, err := Load(env(map[string]string{
		"SERVICE_NAME": "gw", "POD_NAME": "p", "WS_PORT": "9000", "ADMIN_PORT": "0",
		"LOG_LEVEL": "debug", "DRAIN_DELAY": "0s", "SHUTDOWN_TIMEOUT": "2m",
		"JWKS_URL": "https://auth.example/jwks", "JWT_ISSUER": "iss", "JWT_AUDIENCE": "aud", "WS_MAX_CONNECTIONS": "500", "WS_RECONNECTS_PER_SECOND": "50",
		"REDIS_ADDR": "10.0.0.5:6380", "GRPC_ADVERTISE_ADDR": "10.0.4.18:9090", "WS_REGISTRY_TTL": "30s",
		"KAFKA_BROKERS": "k1:9092, k2:9093", "GRPC_PORT": "9091", "GATEWAY_GRPC_TOKEN": strings.Repeat("k", 32), "OTLP_TRACES_ADDR": "jaeger:4317",
		"TLS_DIR": "/etc/tls", "REDIS_USER": "gw", "REDIS_PASSWORD": strings.Repeat("r", 32), "GATEWAY_GRPC_TOKEN_BEFORE": strings.Repeat("b", 32),
	}))
	if err != nil {
		t.Fatal(err)
	}
	if cfg.ServiceName != "gw" || cfg.WSPort != 9000 || cfg.AdminPort != 0 || cfg.LogLevel != slog.LevelDebug ||
		cfg.DrainDelay != 0 || cfg.ShutdownTimeout != 2*time.Minute || cfg.JWKSURL != "https://auth.example/jwks" ||
		cfg.JWTIssuer != "iss" || cfg.JWTAudience != "aud" || cfg.MaxConnections != 500 || cfg.ReconnectsPerSec != 50 ||
		cfg.RedisAddr != "10.0.0.5:6380" || cfg.AdvertiseAddr != "10.0.4.18:9090" || cfg.RegistryTTL != 30*time.Second ||
		cfg.GRPCPort != 9091 || cfg.GRPCToken.Reveal() != strings.Repeat("k", 32) ||
		!slices.Equal(cfg.KafkaBrokers, []string{"k1:9092", "k2:9093"}) || cfg.TracesAddr != "jaeger:4317" ||
		cfg.TLSDir != "/etc/tls" || cfg.RedisUser != "gw" || cfg.RedisPassword.Reveal() != strings.Repeat("r", 32) ||
		cfg.GRPCTokenBefore.Reveal() != strings.Repeat("b", 32) {
		t.Fatalf("got %+v", cfg)
	}
}

// A typo must stop the start, and every typo is reported at once.
func TestEveryBadValueIsReportedTogether(t *testing.T) {
	_, err := Load(env(map[string]string{
		"WS_PORT": "80800", "ADMIN_PORT": "http", "LOG_LEVEL": "inf",
		"DRAIN_DELAY": "5", "SHUTDOWN_TIMEOUT": "1h", "GATEWAY_GRPC_TOKEN": "hunter2",
	}))
	if err == nil {
		t.Fatal("bad values were accepted")
	}
	for _, key := range []string{"WS_PORT", "ADMIN_PORT", "LOG_LEVEL", "DRAIN_DELAY", "SHUTDOWN_TIMEOUT", "GATEWAY_GRPC_TOKEN"} {
		if !strings.Contains(err.Error(), key) {
			t.Errorf("error does not name %s: %v", key, err)
		}
	}
	if strings.Contains(err.Error(), "hunter2") {
		t.Error("the error shows the token")
	}
}

func TestOutOfRangeValuesAreRefused(t *testing.T) {
	for name, values := range map[string]map[string]string{
		"negative port":           {"WS_PORT": "-1"},
		"drain over a minute":     {"DRAIN_DELAY": "2m"},
		"negative drain":          {"DRAIN_DELAY": "-1s"},
		"shutdown under a second": {"SHUTDOWN_TIMEOUT": "10ms"},
		"same port twice":         {"WS_PORT": "9000", "ADMIN_PORT": "9000"},
		"gRPC on the admin port":  {"GRPC_PORT": "8091"},
		"gRPC on the WS port":     {"GRPC_PORT": "8090"},
		"no gRPC token":           {"GATEWAY_GRPC_TOKEN": ""},
		"gRPC token too short":    {"GATEWAY_GRPC_TOKEN": token[1:]},
		"old token too short":     {"GATEWAY_GRPC_TOKEN_BEFORE": token[1:]},
		"no Redis password":       {"REDIS_PASSWORD": ""},
		"short Redis password":    {"REDIS_PASSWORD": "uber_local"},
		"JWKS without encryption": {"JWKS_URL": "http://core-platform:8080/api/v1/auth/jwks"},
		"JWKS not a URL":          {"JWKS_URL": "core-platform/jwks"},
		"JWKS over ftp":           {"JWKS_URL": "ftp://core-platform/jwks"},
		"no socket allowed":       {"WS_MAX_CONNECTIONS": "0"},
		"no reconnects":           {"WS_RECONNECTS_PER_SECOND": "0"},
		"too slow for a full pod": {"WS_RECONNECTS_PER_SECOND": "700"}, // 20,000 sockets: 29 s, and 8 s for the last ones
		"socket cap not a number": {"WS_MAX_CONNECTIONS": "lots"},
		"Redis without a port":    {"REDIS_ADDR": "redis"},
		"Redis port out of range": {"REDIS_ADDR": "redis:70000"},
		"Redis as a URL":          {"REDIS_ADDR": "redis://redis:6379"},
		"traces to a URL":         {"OTLP_TRACES_ADDR": "http://jaeger:4317"},
		"Kafka without a port":    {"KAFKA_BROKERS": "kafka-1:9092,kafka-2"},
		"Kafka list with a gap":   {"KAFKA_BROKERS": "kafka-1:9092,,kafka-2:9092"},
		"advertise without host":  {"GRPC_ADVERTISE_ADDR": ":9090"},
		"registry TTL under 3 s":  {"WS_REGISTRY_TTL": "1s"},
		"registry TTL over 10 m":  {"WS_REGISTRY_TTL": "1h"},
	} {
		if _, err := Load(env(values)); err == nil {
			t.Errorf("%s: accepted %v", name, values)
		}
	}
}

// A pod that accepts more sockets than it has memory for is killed by Linux, and
// all its phones with it.
func TestTheSocketsMustFitIntoTheMemory(t *testing.T) {
	before := containerMemory
	defer func() { containerMemory = before }()
	for _, c := range []struct {
		memoryMB int64
		sockets  string
		fits     bool
	}{
		{0, "", true}, // no limit
		{256, "", false},
		{256, "4000", true},
		{256, "4500", false},
		{1024, "20000", false},
		{1100, "20000", true},
		{32, "1", false},
	} {
		containerMemory = func() int64 { return c.memoryMB << 20 }
		cfg, err := Load(env(map[string]string{"WS_MAX_CONNECTIONS": c.sockets}))
		if (err == nil) != c.fits {
			t.Errorf("%q sockets in %d MB: %v", c.sockets, c.memoryMB, err)
		}
		if err != nil && !strings.Contains(err.Error(), "WS_MAX_CONNECTIONS") {
			t.Errorf("the error does not name the setting: %v", err)
		}
		if cfg.MemoryLimit != c.memoryMB<<20 {
			t.Errorf("limit is %d, want %d MB", cfg.MemoryLimit, c.memoryMB)
		}
	}
}

func TestAllPortsMayBeZeroInTests(t *testing.T) {
	if _, err := Load(env(map[string]string{"WS_PORT": "0", "ADMIN_PORT": "0", "GRPC_PORT": "0"})); err != nil {
		t.Fatal(err)
	}
}
