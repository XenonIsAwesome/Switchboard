// switchboard-server links Switchboard phones and call gateways. It keeps the device registry and
// availability windows, wakes phones with FCM, and relays end-to-end sealed signaling. It never
// carries call audio and never sees call content.
package main

import (
	"context"
	"flag"
	"fmt"
	"log"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"
)

func usage() {
	fmt.Fprintln(os.Stderr, `usage: switchboard-server <command> [-config server.toml]

  init            create the data directory and print a one-time gateway token (shown once)
  gateway-token   print another one-time gateway token (for an additional gateway)
  run             start the server`)
	os.Exit(2)
}

func main() {
	if len(os.Args) < 2 {
		usage()
	}
	cmd := os.Args[1]
	fs := flag.NewFlagSet(cmd, flag.ExitOnError)
	cfgPath := fs.String("config", "server.toml", "path to server.toml")
	fs.Parse(os.Args[2:])
	cfg, err := loadConfig(*cfgPath)
	if err != nil {
		log.Fatal(err)
	}
	if v := os.Getenv("SB_MIN_RING_SECONDS"); v != "" {
		fmt.Sscanf(v, "%d", &minRingSeconds)
	}
	switch cmd {
	case "init", "gateway-token":
		st, err := openStore(cfg.DataDir)
		if err != nil {
			log.Fatal(err)
		}
		defer st.Close()
		tok := newToken("sbb_")
		if err := st.AddEnrollToken(tok, "gateway", "", 100*365*24*time.Hour, time.Now()); err != nil {
			log.Fatal(err)
		}
		if cmd == "init" {
			fmt.Printf("Data directory ready: %s\n", cfg.DataDir)
		}
		fmt.Printf("Gateway token (shown once, put it in gateway.toml):\n%s\n", tok)
	case "run":
		run(cfg)
	default:
		usage()
	}
}

func run(cfg *Config) {
	if err := checkTransport(cfg); err != nil {
		log.Fatal(err)
	}
	st, err := openStore(cfg.DataDir)
	if err != nil {
		log.Fatal(err)
	}
	defer st.Close()
	var p Pusher
	if cfg.FCMMode == "fake" {
		p = &fakePusher{}
		log.Print("FCM_MODE=fake: pushes are logged, not sent")
	} else {
		if cfg.FCMServiceAccount == "" {
			log.Fatal("fcm_service_account is required unless FCM_MODE=fake")
		}
		if p, err = newFCMPusher(cfg.FCMServiceAccount); err != nil {
			log.Fatalf("fcm: %v", err)
		}
	}
	srv := newServer(cfg, st, p)
	go func() {
		for range time.Tick(time.Hour) {
			st.PurgeInbox(time.Now())
			st.PurgeExpiredEnrollTokens(time.Now())
		}
	}()
	go func() {
		for range time.Tick(time.Minute) {
			srv.hub.sweep()
		}
	}()
	st.PurgeInbox(time.Now())

	hs := &http.Server{Addr: cfg.Listen, Handler: srv.Handler(), ReadHeaderTimeout: 10 * time.Second}
	if cfg.TLSCert != "" {
		hs.TLSConfig = tlsConfig()
		if cfg.RedirectListen != "" {
			go func() { log.Print(http.ListenAndServe(cfg.RedirectListen, redirectHandler(cfg.PublicURL))) }()
		}
	}
	go func() {
		log.Printf("listening on %s", cfg.Listen)
		if cfg.TLSCert != "" {
			err = hs.ListenAndServeTLS(cfg.TLSCert, cfg.TLSKey)
		} else {
			err = hs.ListenAndServe()
		}
		if err != http.ErrServerClosed {
			log.Fatal(err)
		}
	}()
	sig := make(chan os.Signal, 1)
	signal.Notify(sig, syscall.SIGINT, syscall.SIGTERM)
	<-sig
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	hs.Shutdown(ctx)
}
