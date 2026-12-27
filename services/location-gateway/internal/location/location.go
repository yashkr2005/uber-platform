// Package location keeps every driver's live position in Redis, indexed by
// H3 hexagon, so that dispatch can ask "who is near this rider?" without
// looking at every driver in the city. It also refuses positions a car
// cannot have reached (see Store).
package location

import (
	"fmt"
	"math"

	"github.com/uber/h3-go/v4"
)

// Resolution of the H3 grid: hexagons of about 0.74 km², 0.5 km per edge.
// A cell and its six neighbours cover about 5 km², a first search ring in
// a city.
const Resolution = 8

// Ping is one GPS position from a driver. The gateway has already checked
// that it can exist (ranges, not 0,0). Driver and city come from the
// verified access token, never from the message.
type Ping struct {
	DriverID  string
	CityID    string
	Lat, Lng  float64
	Heading   *float64 // degrees from north, when the phone knows it
	SpeedMps  *float64
	AccuracyM *float64
	ImpactG   *float64 // the hardest since the last position, if there was one; for the safety check, not kept in Redis
}

// Position is an accepted Ping, exactly as Redis stored it.
type Position struct {
	Ping
	Cell   string // H3
	SeenMs int64  // Redis' clock, unix ms; phone clocks are not trusted
}

// Cell returns the H3 cell that contains a position, as the usual
// 15-character text ("8860145b49fffff").
func Cell(lat, lng float64) (string, error) {
	cell, err := h3.LatLngToCell(h3.NewLatLng(lat, lng), Resolution)
	if err != nil {
		return "", fmt.Errorf("H3 cell: %w", err)
	}
	return cell.String(), nil
}

// round6 rounds to 6 decimals (11 cm). The cell is computed from the
// rounded position, the one that is stored, so a reader who computes the
// cell again gets the same one, also right on a border.
func round6(degrees float64) float64 { return math.Round(degrees*1e6) / 1e6 }

// round1 rounds heading, speed, accuracy and impact to 1 decimal.
func round1(v *float64) *float64 {
	if v == nil {
		return nil
	}
	r := math.Round(*v*10) / 10
	return &r
}
