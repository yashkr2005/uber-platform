package location

import (
	"encoding/csv"
	"os"
	"strconv"
	"testing"
)

// core-platform names the hexagon of a rider, this service that of a driver,
// each with its own H3 library. Surge pricing compares the two. The Java test
// (HexagonsTest) reads the same file.
func TestGoAndJavaNameTheSameHexagons(t *testing.T) {
	file, err := os.Open("../../../../api/testdata/hexagons.csv")
	if err != nil {
		t.Fatal(err)
	}
	defer file.Close()
	r := csv.NewReader(file)
	r.Comment = '#'
	points, err := r.ReadAll()
	if err != nil {
		t.Fatal(err)
	}
	if len(points) < 50 {
		t.Fatalf("only %d points", len(points))
	}
	for _, p := range points {
		lat, errLat := strconv.ParseFloat(p[0], 64)
		lng, errLng := strconv.ParseFloat(p[1], 64)
		cell, err := Cell(lat, lng)
		if errLat != nil || errLng != nil || err != nil || cell != p[2] {
			t.Errorf("%v: got %s (%v)", p, cell, err)
		}
	}
}
