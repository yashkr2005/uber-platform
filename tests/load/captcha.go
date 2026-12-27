package main

import (
	"fmt"
	"net/http"
	"time"
)

// captcha stands in for Cloudflare during `make attacks`: a flood of requests for codes must
// not become a flood at somebody else's service. It says yes to everybody, like the people who
// solve CAPTCHAs for bots, so what is tested is what stands behind the CAPTCHA.
func captcha() error {
	server := &http.Server{Addr: ":8096", ReadHeaderTimeout: 5 * time.Second,
		Handler: http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
			w.Header().Set("Content-Type", "application/json")
			fmt.Fprint(w, `{"success":true,"error-codes":[]}`)
		})}
	return server.ListenAndServe()
}
