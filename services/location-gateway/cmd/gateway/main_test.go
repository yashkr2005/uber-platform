package main

import (
	"bytes"
	"context"
	"encoding/json"
	"strings"
	"sync"
	"testing"
	"time"
)

type syncBuffer struct {
	mu  sync.Mutex
	buf bytes.Buffer
}

func (b *syncBuffer) Write(p []byte) (int, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.Write(p)
}

func (b *syncBuffer) String() string {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.String()
}

func TestABadConfigExitsWith2AndSaysWhyInJSON(t *testing.T) {
	var out syncBuffer
	code := run(context.Background(), func(key string) string {
		return map[string]string{"WS_PORT": "80800", "LOG_LEVEL": "loud"}[key]
	}, &out)

	if code != 2 {
		t.Fatalf("exit code %d, want 2", code)
	}
	var line map[string]any
	if err := json.Unmarshal([]byte(strings.TrimSpace(out.String())), &line); err != nil {
		t.Fatalf("not one JSON line: %q", out.String())
	}
	msg, _ := line["error"].(map[string]any)["message"].(string)
	if line["message"] != "config_invalid" || !strings.Contains(msg, "WS_PORT") || !strings.Contains(msg, "LOG_LEVEL") {
		t.Fatalf("line: %v", line)
	}
}

func TestStartsAndStopsCleanly(t *testing.T) {
	var out syncBuffer
	ctx, sigterm := context.WithCancel(context.Background())
	exit := make(chan int, 1)
	go func() {
		exit <- run(ctx, func(key string) string {
			return map[string]string{"WS_PORT": "0", "ADMIN_PORT": "0", "DRAIN_DELAY": "0s", "POD_NAME": "gw-test"}[key]
		}, &out)
	}()

	for deadline := time.Now().Add(5 * time.Second); !strings.Contains(out.String(), "gateway_started"); {
		if time.Now().After(deadline) {
			t.Fatalf("never started: %s", out.String())
		}
		time.Sleep(10 * time.Millisecond)
	}
	sigterm()
	select {
	case code := <-exit:
		if code != 0 {
			t.Fatalf("exit code %d: %s", code, out.String())
		}
	case <-time.After(5 * time.Second):
		t.Fatal("did not stop")
	}
	if !strings.Contains(out.String(), `"node":{"name":"gw-test"}`) {
		t.Fatalf("POD_NAME not in the logs: %s", out.String())
	}
}
