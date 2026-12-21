package main

import (
	"testing"
	"time"
)

func at(t *testing.T, tz, s string) time.Time {
	t.Helper()
	loc, err := time.LoadLocation(tz)
	if err != nil {
		t.Fatal(err)
	}
	v, err := time.ParseInLocation("2006-01-02 15:04", s, loc)
	if err != nil {
		t.Fatal(err)
	}
	return v
}

func weekdays() []int { return []int{1, 2, 3, 4, 5} }

func TestDisabledIsAlwaysAvailable(t *testing.T) {
	a := Availability{Enabled: false, Timezone: "UTC", Windows: []Window{}}
	st := a.Evaluate(at(t, "UTC", "2026-03-04 03:00"))
	if !st.AvailableNow || st.NextAvailableAt != nil || st.AvailableForMinutes != nil {
		t.Fatalf("%+v", st)
	}
}

func TestWeekdaySetAndNextWindow(t *testing.T) {
	a := Availability{Enabled: true, Timezone: "Europe/Berlin", Windows: []Window{{Days: weekdays(), Start: "09:00", End: "17:00"}}}
	// Wed 2026-03-04 10:00 -> available, 7h left
	st := a.Evaluate(at(t, "Europe/Berlin", "2026-03-04 10:00"))
	if !st.AvailableNow || *st.AvailableForMinutes != 420 || st.NextAvailableAt != nil {
		t.Fatalf("%+v", st)
	}
	// Fri 18:00 -> next is Monday 09:00, 8h long
	st = a.Evaluate(at(t, "Europe/Berlin", "2026-03-06 18:00"))
	if st.AvailableNow || st.NextAvailableAt == nil || *st.NextAvailableAt != "2026-03-09T09:00:00+01:00" || *st.AvailableForMinutes != 480 {
		t.Fatalf("%+v %v", st, *st.NextAvailableAt)
	}
	// Saturday: still Monday
	st = a.Evaluate(at(t, "Europe/Berlin", "2026-03-07 12:00"))
	if st.AvailableNow || *st.NextAvailableAt != "2026-03-09T09:00:00+01:00" {
		t.Fatalf("%+v", st)
	}
	// boundaries: start inclusive, end exclusive
	if !a.Evaluate(at(t, "Europe/Berlin", "2026-03-04 09:00")).AvailableNow || a.Evaluate(at(t, "Europe/Berlin", "2026-03-04 17:00")).AvailableNow {
		t.Fatal("boundary")
	}
}

func TestOvernightWindow(t *testing.T) {
	a := Availability{Enabled: true, Timezone: "UTC", Windows: []Window{{Days: []int{5}, Start: "22:00", End: "06:00"}}} // Fridays
	// Saturday 02:00 belongs to Friday's window
	st := a.Evaluate(at(t, "UTC", "2026-03-07 02:00"))
	if !st.AvailableNow || *st.AvailableForMinutes != 240 {
		t.Fatalf("%+v", st)
	}
	// Saturday 22:30 does not (window only starts Fridays)
	st = a.Evaluate(at(t, "UTC", "2026-03-07 22:30"))
	if st.AvailableNow || *st.NextAvailableAt != "2026-03-13T22:00:00Z" || *st.AvailableForMinutes != 480 {
		t.Fatalf("%+v", st)
	}
	// Friday 23:00: available, 7h left
	st = a.Evaluate(at(t, "UTC", "2026-03-06 23:00"))
	if !st.AvailableNow || *st.AvailableForMinutes != 420 {
		t.Fatalf("%+v", st)
	}
}

func TestAdjacentWindowsMerge(t *testing.T) {
	a := Availability{Enabled: true, Timezone: "UTC", Windows: []Window{
		{Days: weekdays(), Start: "09:00", End: "12:00"}, {Days: weekdays(), Start: "12:00", End: "15:00"}}}
	st := a.Evaluate(at(t, "UTC", "2026-03-04 10:00"))
	if *st.AvailableForMinutes != 300 {
		t.Fatalf("%+v", st)
	}
}

func TestTimeZoneConversion(t *testing.T) {
	a := Availability{Enabled: true, Timezone: "Asia/Tokyo", Windows: []Window{{Days: []int{1, 2, 3, 4, 5, 6, 7}, Start: "08:00", End: "10:00"}}}
	now := at(t, "UTC", "2026-03-04 00:00") // 09:00 in Tokyo
	st := a.Evaluate(now)
	if !st.AvailableNow || *st.AvailableForMinutes != 60 {
		t.Fatalf("%+v", st)
	}
	if st.Now != "2026-03-04T09:00:00+09:00" {
		t.Fatalf("now should be in the schedule's zone: %s", st.Now)
	}
}

func TestDaylightSavingChange(t *testing.T) {
	// US spring forward 2026-03-08: 02:00 -> 03:00 in New York. A 01:00-04:00 window is 2h long that night.
	a := Availability{Enabled: true, Timezone: "America/New_York", Windows: []Window{{Days: []int{7}, Start: "01:00", End: "04:00"}}}
	st := a.Evaluate(at(t, "America/New_York", "2026-03-08 00:30"))
	if st.AvailableNow || *st.AvailableForMinutes != 120 || *st.NextAvailableAt != "2026-03-08T01:00:00-05:00" {
		t.Fatalf("%+v", st)
	}
	// Fall back 2026-11-01: 02:00 -> 01:00; the same window is 4h long.
	st = a.Evaluate(at(t, "America/New_York", "2026-11-01 00:30"))
	if *st.AvailableForMinutes != 240 {
		t.Fatalf("%+v", st)
	}
	// Offset changes between "now" and the next window: Sat evening EST, window starts Sunday in EDT.
	st = a.Evaluate(at(t, "America/New_York", "2026-03-07 20:00"))
	if *st.NextAvailableAt != "2026-03-08T01:00:00-05:00" {
		t.Fatalf("%+v", st)
	}
	st = a.Evaluate(at(t, "America/New_York", "2026-03-08 04:00"))
	if *st.NextAvailableAt != "2026-03-15T01:00:00-04:00" {
		t.Fatalf("offset must follow DST: %+v", st)
	}
}

func TestNoFutureWindow(t *testing.T) {
	a := Availability{Enabled: true, Timezone: "UTC", Windows: []Window{}}
	st := a.Evaluate(at(t, "UTC", "2026-03-04 10:00"))
	if st.AvailableNow || st.NextAvailableAt != nil || st.AvailableForMinutes != nil {
		t.Fatalf("%+v", st)
	}
}

func TestValidate(t *testing.T) {
	bad := []Availability{
		{Timezone: "Nope/Zone"},
		{Timezone: "UTC", Windows: []Window{{Days: []int{8}, Start: "09:00", End: "10:00"}}},
		{Timezone: "UTC", Windows: []Window{{Days: []int{1}, Start: "9:00", End: "10:00"}}},
		{Timezone: "UTC", Windows: []Window{{Days: nil, Start: "09:00", End: "10:00"}}},
	}
	for i, a := range bad {
		if a.Validate() == nil {
			t.Errorf("case %d should be invalid", i)
		}
	}
	ok := Availability{Timezone: "UTC", Windows: []Window{{Days: []int{1}, Start: "09:00", End: "10:00"}}}
	if err := ok.Validate(); err != nil {
		t.Fatal(err)
	}
}
