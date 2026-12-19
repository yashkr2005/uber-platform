package logging

import (
	"log/slog"
	"strconv"
)

// Secret holds a credential (an access token, an API key). It prints as
// [REDACTED] in logs, JSON and fmt; Reveal() is the one way to the value.
type Secret string

// PhoneNumber holds a phone number. Fully masked, like core-platform, which
// never logs numbers: the user ID is what ties log lines to a person.
type PhoneNumber string

// RidePIN holds the 4-digit code a rider tells the driver at pickup.
type RidePIN string

const (
	redactedSecret = "[REDACTED]"
	redactedPhone  = "[REDACTED_PHONE]"
	redactedPIN    = "[REDACTED_PIN]"
)

// Reveal returns the real value, for the code that must use it (to verify a
// token, to send an SMS). Easy to audit: search the code for ".Reveal()".
func (s Secret) Reveal() string      { return string(s) }
func (p PhoneNumber) Reveal() string { return string(p) }
func (p RidePIN) Reveal() string     { return string(p) }

// slog: the value written for an attribute.
func (Secret) LogValue() slog.Value      { return slog.StringValue(redactedSecret) }
func (PhoneNumber) LogValue() slog.Value { return slog.StringValue(redactedPhone) }
func (RidePIN) LogValue() slog.Value     { return slog.StringValue(redactedPIN) }

// fmt: %v, %s, %q and %x use String; %#v uses GoString.
//
// One gap fmt leaves: it cannot call methods on an unexported struct field,
// so fmt.Sprint(struct{ token Secret }{...}) prints the raw value. Keep such
// fields exported or never print the struct; Mask in the logger still
// catches tokens and numbers in whatever text reaches a log line.
func (Secret) String() string        { return redactedSecret }
func (PhoneNumber) String() string   { return redactedPhone }
func (RidePIN) String() string       { return redactedPIN }
func (Secret) GoString() string      { return redactedSecret }
func (PhoneNumber) GoString() string { return redactedPhone }
func (RidePIN) GoString() string     { return redactedPIN }

// encoding/json, which slog uses for structs and maps: a Secret field inside
// a logged struct is masked too. slog's LogValuer alone does not look inside
// structs.
func (Secret) MarshalJSON() ([]byte, error)      { return quoted(redactedSecret), nil }
func (PhoneNumber) MarshalJSON() ([]byte, error) { return quoted(redactedPhone), nil }
func (RidePIN) MarshalJSON() ([]byte, error)     { return quoted(redactedPIN), nil }

func quoted(s string) []byte { return strconv.AppendQuote(nil, s) }
