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

func env(values map[string]string) func(string) string {
	return func(key string) string { return values[key] }
}

func TestDefaults(t *testing.T) {
	cfg, err := Load(env(map[string]string{"POD_NAME": "gw-1"}))
	if err != nil {
		t.Fatal(err)
	}
	want := Config{
		ServiceName: "location-gateway", PodName: "gw-1", WSPort: 8090, AdminPort: 8091,
		LogLevel: slog.LevelInfo, DrainDelay: 5 * time.Second, ShutdownTimeout: 30 * time.Second,
		JWKSURL: "http://core-platform:8080/.well-known/jwks.json", JWTIssuer: "uber-platform",
		JWTAudience: "uber-apps", MaxConnections: 20000,
		RedisAddr: "redis:6379", KafkaBrokers: []string{"kafka:29092"}, AdvertiseAddr: net.JoinHostPort(hostname(), "9090"), RegistryTTL: time.Minute,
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
		"JWKS_URL": "https://auth.example/jwks", "JWT_ISSUER": "iss", "JWT_AUDIENCE": "aud", "WS_MAX_CONNECTIONS": "500",
		"REDIS_ADDR": "10.0.0.5:6380", "GRPC_ADVERTISE_ADDR": "10.0.4.18:9090", "WS_REGISTRY_TTL": "30s",
		"KAFKA_BROKERS": "k1:9092, k2:9093",
	}))
	if err != nil {
		t.Fatal(err)
	}
	if cfg.ServiceName != "gw" || cfg.WSPort != 9000 || cfg.AdminPort != 0 || cfg.LogLevel != slog.LevelDebug ||
		cfg.DrainDelay != 0 || cfg.ShutdownTimeout != 2*time.Minute || cfg.JWKSURL != "https://auth.example/jwks" ||
		cfg.JWTIssuer != "iss" || cfg.JWTAudience != "aud" || cfg.MaxConnections != 500 ||
		cfg.RedisAddr != "10.0.0.5:6380" || cfg.AdvertiseAddr != "10.0.4.18:9090" || cfg.RegistryTTL != 30*time.Second ||
		!slices.Equal(cfg.KafkaBrokers, []string{"k1:9092", "k2:9093"}) {
		t.Fatalf("got %+v", cfg)
	}
}

// A typo must stop the start, and every typo is reported at once.
func TestEveryBadValueIsReportedTogether(t *testing.T) {
	_, err := Load(env(map[string]string{
		"WS_PORT": "80800", "ADMIN_PORT": "http", "LOG_LEVEL": "inf",
		"DRAIN_DELAY": "5", "SHUTDOWN_TIMEOUT": "1h",
	}))
	if err == nil {
		t.Fatal("bad values were accepted")
	}
	for _, key := range []string{"WS_PORT", "ADMIN_PORT", "LOG_LEVEL", "DRAIN_DELAY", "SHUTDOWN_TIMEOUT"} {
		if !strings.Contains(err.Error(), key) {
			t.Errorf("error does not name %s: %v", key, err)
		}
	}
}

func TestOutOfRangeValuesAreRefused(t *testing.T) {
	for name, values := range map[string]map[string]string{
		"negative port":           {"WS_PORT": "-1"},
		"drain over a minute":     {"DRAIN_DELAY": "2m"},
		"negative drain":          {"DRAIN_DELAY": "-1s"},
		"shutdown under a second": {"SHUTDOWN_TIMEOUT": "10ms"},
		"same port twice":         {"WS_PORT": "9000", "ADMIN_PORT": "9000"},
		"JWKS not a URL":          {"JWKS_URL": "core-platform/jwks"},
		"JWKS over ftp":           {"JWKS_URL": "ftp://core-platform/jwks"},
		"no socket allowed":       {"WS_MAX_CONNECTIONS": "0"},
		"socket cap not a number": {"WS_MAX_CONNECTIONS": "lots"},
		"Redis without a port":    {"REDIS_ADDR": "redis"},
		"Redis port out of range": {"REDIS_ADDR": "redis:70000"},
		"Redis as a URL":          {"REDIS_ADDR": "redis://redis:6379"},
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

func TestBothPortsMayBeZeroInTests(t *testing.T) {
	if _, err := Load(env(map[string]string{"WS_PORT": "0", "ADMIN_PORT": "0"})); err != nil {
		t.Fatal(err)
	}
}
