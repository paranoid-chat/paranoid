package main

import (
	"encoding/binary"
	"encoding/hex"
	"fmt"
)

const (
	TypeGroupText byte = 4
	TypeGroupCtl  byte = 5
)

var groupNames = map[string]string{}

func groupLabel(gid []byte) string {
	k := hex.EncodeToString(gid)
	if n, ok := groupNames[k]; ok {
		return n
	}
	return k[:8]
}

func groupLine(name, when string, typ byte, body []byte) string {
	if len(body) < 18 {
		return fmt.Sprintf("[%s] message de groupe illisible de %s", when, name)
	}
	gid := body[:16]
	if typ == TypeGroupText {
		return fmt.Sprintf("[%s] [groupe %s] %s : %s", when, groupLabel(gid), name, body[18:])
	}
	if len(body) < 19 {
		return fmt.Sprintf("[%s] message de groupe illisible de %s", when, name)
	}
	version := binary.BigEndian.Uint16(body[17:19])
	data := body[19:]
	switch body[16] {
	case 1:
		if len(data) < 2 || len(data) < 1+int(data[0])+1 {
			return fmt.Sprintf("[%s] [groupe %s] liste illisible de %s", when, groupLabel(gid), name)
		}
		nl := int(data[0])
		gname := string(data[1 : 1+nl])
		count := int(data[1+nl])
		groupNames[hex.EncodeToString(gid)] = gname
		return fmt.Sprintf("[%s] [groupe %s] liste version %d de %s, %d membres", when, gname, version, name, count)
	case 2:
		return fmt.Sprintf("[%s] [groupe %s] %s a quitté le groupe", when, groupLabel(gid), name)
	case 3:
		missing := 0
		if len(data) > 0 {
			missing = int(data[0])
		}
		return fmt.Sprintf("[%s] [groupe %s] %s gère les groupes (version %d, %d contact(s) manquant(s))", when, groupLabel(gid), name, version, missing)
	}
	return fmt.Sprintf("[%s] [groupe %s] action %d ignorée de %s", when, groupLabel(gid), body[16], name)
}
