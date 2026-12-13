package main

// Use the rows from the menu, not every server with the same profile title.
type serverEdit struct {
	Action  string `json:"action"`
	Targets []struct {
		Name      string `json:"name"`
		ProfileID string `json:"profileId"`
	} `json:"targets"`
	ConfirmAll bool `json:"confirmAll"`
}

func (edit serverEdit) valid(list []ServerView) bool {
	switch edit.Action {
	case "regular", "lte", "both", "on", "off":
	default:
		return false
	}
	if len(edit.Targets) == 0 {
		return false
	}
	rows := make(map[string]ServerView, len(list))
	for _, s := range list {
		rows[s.Name] = s
	}
	for _, t := range edit.Targets {
		s, ok := rows[t.Name]
		if !ok || s.ProfileID != t.ProfileID {
			return false
		}
		delete(rows, t.Name)
	}
	if edit.Action == "off" && !edit.ConfirmAll {
		for _, s := range rows {
			if !s.Off {
				return true
			}
		}
		return false
	}
	return true
}

func (edit serverEdit) apply(d *PrefsData, list []ServerView) {
	changed := map[string]bool{}
	for _, t := range edit.Targets {
		changed[t.Name] = true
	}
	kept := make([]string, 0, len(d.Off))
	for _, name := range d.Off {
		if !changed[name] {
			kept = append(kept, name)
		}
	}
	d.Off = kept
	if d.Roles == nil {
		d.Roles = map[string]string{}
	}
	for i, s := range list {
		if !changed[s.Name] {
			continue
		}
		list[i].Off = edit.Action == "off"
		switch edit.Action {
		case "off":
			d.Off = append(d.Off, s.Name)
			if d.Pinned == s.Name {
				d.Pinned = ""
			}
		case "on":
		default:
			d.Roles[s.Name] = edit.Action
			list[i].Group = edit.Action
		}
	}
	// Preserve a selected profile when moving its last eligible member.
	moved := ""
	found := false
	for _, s := range list {
		if s.ProfileID == "" {
			continue
		}
		regular, lte := "@profile:"+s.ProfileID, "@lte:"+s.ProfileID
		if d.Pinned != regular && d.Pinned != lte {
			continue
		}
		found = true
		if s.Off {
			continue
		}
		if s.Group == "both" || (s.Group == "lte") == (d.Pinned == lte) {
			return
		}
		if s.Group == "lte" {
			moved = lte
		} else {
			moved = regular
		}
	}
	if found {
		d.Pinned = moved
	}
}
