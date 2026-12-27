// Package logtest helps tests that search log lines for what must not be in them.
package logtest

import "regexp"

var times = regexp.MustCompile(`"@timestamp":"[^"]*"`)

// WithoutTimes takes the times out of log lines. A test that looks for the latitude "12.97" finds it
// in 18:17:12.97 as well, and one line in a thousand has the PIN "4821" among its nanoseconds.
func WithoutTimes(logs string) string {
	return times.ReplaceAllString(logs, "")
}
