package main

import (
	"errors"
	"fmt"
	"sort"
	"strings"
	"time"
	_ "time/tzdata" // zone database embedded so the container needs no tzdata package
)

// Window is one weekly availability window. Days are ISO weekdays (1 = Monday ... 7 = Sunday)
// and the window starts on those days. End at or before Start means the window ends the next day.
type Window struct {
	Days  []int  `json:"days"`
	Start string `json:"start"` // HH:MM, 24h, in the schedule's time zone
	End   string `json:"end"`
}

type Availability struct {
	Enabled  bool     `json:"enabled"`
	Timezone string   `json:"timezone"`
	Windows  []Window `json:"windows"`
}

// Status is what an agent hears: the same fields as the get_availability tool.
type Status struct {
	AvailableNow        bool    `json:"available_now"`
	Now                 string  `json:"now"`
	NextAvailableAt     *string `json:"next_available_at"`
	AvailableForMinutes *int    `json:"available_for_minutes"`
}

func parseClock(s string) (h, m int, err error) {
	if len(s) != 5 || s[2] != ':' {
		return 0, 0, fmt.Errorf("bad time %q, want HH:MM", s)
	}
	if _, err := fmt.Sscanf(s, "%02d:%02d", &h, &m); err != nil || h < 0 || h > 23 || m < 0 || m > 59 {
		return 0, 0, fmt.Errorf("bad time %q, want HH:MM", s)
	}
	return h, m, nil
}

func (a *Availability) Validate() error {
	if _, err := time.LoadLocation(a.Timezone); err != nil || strings.TrimSpace(a.Timezone) == "" {
		return fmt.Errorf("unknown time zone %q", a.Timezone)
	}
	if len(a.Windows) > 100 {
		return errors.New("too many windows")
	}
	for i, w := range a.Windows {
		if len(w.Days) == 0 {
			return fmt.Errorf("window %d has no days", i)
		}
		for _, d := range w.Days {
			if d < 1 || d > 7 {
				return fmt.Errorf("window %d: day %d out of range 1-7", i, d)
			}
		}
		if _, _, err := parseClock(w.Start); err != nil {
			return err
		}
		if _, _, err := parseClock(w.End); err != nil {
			return err
		}
	}
	return nil
}

type interval struct{ start, end time.Time }

func isoWeekday(t time.Time) int {
	if t.Weekday() == time.Sunday {
		return 7
	}
	return int(t.Weekday())
}

// intervals returns the merged availability intervals overlapping [from-1d, from+horizon].
func (a *Availability) intervals(from time.Time, loc *time.Location, horizonDays int) []interval {
	var out []interval
	base := from.In(loc)
	for k := -1; k <= horizonDays; k++ {
		day := base.AddDate(0, 0, k)
		for _, w := range a.Windows {
			ok := false
			for _, d := range w.Days {
				if d == isoWeekday(day) {
					ok = true
				}
			}
			if !ok {
				continue
			}
			sh, sm, _ := parseClock(w.Start)
			eh, em, _ := parseClock(w.End)
			s := time.Date(day.Year(), day.Month(), day.Day(), sh, sm, 0, 0, loc)
			e := time.Date(day.Year(), day.Month(), day.Day(), eh, em, 0, 0, loc)
			if !e.After(s) {
				e = time.Date(day.Year(), day.Month(), day.Day()+1, eh, em, 0, 0, loc)
			}
			out = append(out, interval{s, e})
		}
	}
	sort.Slice(out, func(i, j int) bool { return out[i].start.Before(out[j].start) })
	var merged []interval
	for _, iv := range out {
		if n := len(merged); n > 0 && !iv.start.After(merged[n-1].end) {
			if iv.end.After(merged[n-1].end) {
				merged[n-1].end = iv.end
			}
			continue
		}
		merged = append(merged, iv)
	}
	return merged
}

// Evaluate answers "may an agent ring now?" (requirements A1, A3, A4).
// With enforcement off the owner is always available. When available now,
// available_for_minutes is what remains of the current window and next_available_at is null.
// When not, next_available_at is the start of the next window and available_for_minutes its length.
func (a Availability) Evaluate(now time.Time) Status {
	st := Status{Now: now.Format(time.RFC3339)}
	if !a.Enabled {
		st.AvailableNow = true
		return st
	}
	loc, err := time.LoadLocation(a.Timezone)
	if err != nil {
		loc = time.UTC
	}
	local := now.In(loc)
	st.Now = local.Format(time.RFC3339)
	mins := func(d time.Duration) *int { m := int((d + time.Minute - 1) / time.Minute); return &m }
	for _, iv := range a.intervals(now, loc, 15) {
		if !now.Before(iv.start) && now.Before(iv.end) {
			st.AvailableNow = true
			st.AvailableForMinutes = mins(iv.end.Sub(now))
			return st
		}
		if iv.start.After(now) {
			s := iv.start.In(loc).Format(time.RFC3339)
			st.NextAvailableAt = &s
			st.AvailableForMinutes = mins(iv.end.Sub(iv.start))
			return st
		}
	}
	return st
}

func defaultAvailability() Availability {
	return Availability{Enabled: false, Timezone: "UTC", Windows: []Window{}}
}
