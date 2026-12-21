package main

import (
	"crypto/hmac"
	"crypto/sha1"
	"encoding/base64"
	"fmt"
	"time"
)

// turnCredentials derives coturn "use-auth-secret" credentials: the username is
// "<expiry unix>:<id>" and the password is base64(HMAC-SHA1(secret, username)).
func turnCredentials(secret, id string, now time.Time, ttl time.Duration) (username, credential string, expires time.Time) {
	expires = now.Add(ttl)
	username = fmt.Sprintf("%d:%s", expires.Unix(), id)
	m := hmac.New(sha1.New, []byte(secret))
	m.Write([]byte(username))
	credential = base64.StdEncoding.EncodeToString(m.Sum(nil))
	return
}
