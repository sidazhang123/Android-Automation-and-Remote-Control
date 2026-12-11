package main

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"encoding/json"
	"encoding/pem"
	"math/big"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strconv"
	"sync/atomic"
	"testing"
	"time"

	"golang.org/x/crypto/acme"
)

func generateKey(t *testing.T) *ecdsa.PrivateKey {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	return key
}

func TestRenewWithExistingKey(t *testing.T) {
	now := time.Now()
	dir := t.TempDir()
	ip := net.ParseIP("192.0.2.10")
	issuerKey, leafKey := generateKey(t), generateKey(t)
	ca := &x509.Certificate{
		SerialNumber: big.NewInt(1), NotBefore: now.Add(-time.Hour), NotAfter: now.Add(30 * 24 * time.Hour),
		IsCA: true, BasicConstraintsValid: true, KeyUsage: x509.KeyUsageCertSign,
	}
	rootDER, err := x509.CreateCertificate(rand.Reader, ca, ca, &issuerKey.PublicKey, issuerKey)
	if err != nil {
		t.Fatal(err)
	}
	root, err := x509.ParseCertificate(rootDER)
	if err != nil {
		t.Fatal(err)
	}
	roots := x509.NewCertPool()
	roots.AddCert(root)
	keyBytes, err := x509.MarshalECPrivateKey(leafKey)
	if err != nil {
		t.Fatal(err)
	}
	keyPEM := pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: keyBytes})
	if err := os.WriteFile(filepath.Join(dir, "key.pem"), keyPEM, 0600); err != nil {
		t.Fatal(err)
	}
	makeCert := func(end time.Time, address net.IP, key *ecdsa.PrivateKey) []byte {
		t.Helper()
		leaf := &x509.Certificate{SerialNumber: big.NewInt(2), IPAddresses: []net.IP{address},
			NotBefore: now.Add(-time.Hour), NotAfter: end, ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth}}
		der, err := x509.CreateCertificate(rand.Reader, leaf, root, &key.PublicKey, issuerKey)
		if err != nil {
			t.Fatal(err)
		}
		return der
	}
	later := now.Add(160 * time.Hour)
	duePEM := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: makeCert(now.Add(47*time.Hour), ip, leafKey)})
	certPath := filepath.Join(dir, "fullchain.pem")
	if err := os.WriteFile(certPath, duePEM, 0644); err != nil {
		t.Fatal(err)
	}
	for name, invalid := range map[string][]byte{
		"wrong key": makeCert(later, ip, generateKey(t)), "wrong IP": makeCert(later, net.ParseIP("192.0.2.5"), leafKey),
		"too short": makeCert(now.Add(24*time.Hour), ip, leafKey),
	} {
		t.Run(name, func(t *testing.T) {
			if changed, err := renew(dir, ip, now, roots, func() ([][]byte, error) { return [][]byte{invalid}, nil }); err == nil || changed {
				t.Fatal("accepted invalid renewal")
			}
			if b, err := os.ReadFile(certPath); err != nil || !bytes.Equal(b, duePEM) {
				t.Fatal("previous certificate changed on failure")
			}
		})
	}
	valid := makeCert(later, ip, leafKey)
	if changed, err := renew(dir, ip, now, roots, func() ([][]byte, error) { return [][]byte{valid}, nil }); err != nil || !changed {
		t.Fatal("renewal failed:", err)
	}
	if changed, err := renew(dir, ip, now.Add(24*time.Hour), roots, func() ([][]byte, error) {
		t.Fatal("requested a new certificate too early")
		return nil, nil
	}); err != nil || changed {
		t.Fatal("fresh certificate was not retained:", err)
	}
	if b, err := os.ReadFile(filepath.Join(dir, "key.pem")); err != nil || !bytes.Equal(b, keyPEM) {
		t.Fatal("TLS private key changed")
	}
	account, err := accountKey(dir)
	if err != nil {
		t.Fatal(err)
	}
	restored, err := accountKey(dir)
	if err != nil || !account.Public().(*ecdsa.PublicKey).Equal(restored.Public()) {
		t.Fatal("ACME account was not reused")
	}
}

func TestHTTPChallengeThroughWebroot(t *testing.T) {
	webroot := t.TempDir()
	dir := filepath.Join(webroot, ".well-known", "acme-challenge")
	if err := os.MkdirAll(dir, 0755); err != nil {
		t.Fatal(err)
	}
	const token = "Abcabc1234_12345678-z"
	client := &acme.Client{Key: generateKey(t)}
	expected, err := client.HTTP01ChallengeResponse(token)
	if err != nil {
		t.Fatal(err)
	}
	var verified atomic.Bool
	var nonce atomic.Uint64
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		base := "http://" + r.Host
		w.Header().Set("Replay-Nonce", strconv.FormatUint(nonce.Add(1), 10))
		w.Header().Set("Content-Type", "application/json")
		switch r.URL.Path {
		case "/directory":
			json.NewEncoder(w).Encode(map[string]string{"newNonce": base + "/nonce", "newAccount": base + "/account",
				"newOrder": base + "/order", "revokeCert": base + "/revoke", "keyChange": base + "/change"})
		case "/nonce":
			w.WriteHeader(200)
		case "/challenge":
			b, err := os.ReadFile(filepath.Join(dir, token))
			verified.Store(err == nil && string(b) == expected)
			json.NewEncoder(w).Encode(map[string]string{"type": "http-01", "url": base + "/challenge", "status": "valid", "token": token})
		case "/auth":
			json.NewEncoder(w).Encode(map[string]any{"status": "valid", "identifier": map[string]string{"type": "ip", "value": "192.0.2.10"}})
		default:
			http.NotFound(w, r)
		}
	}))
	defer srv.Close()
	client.DirectoryURL = srv.URL + "/directory"
	client.KID = acme.KeyID(srv.URL + "/account/test")
	auth := &acme.Authorization{URI: srv.URL + "/auth", Challenges: []*acme.Challenge{{Type: "http-01", Token: token, URI: srv.URL + "/challenge"}}}
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	if err := authorizeHTTP(ctx, client, auth, webroot); err != nil {
		t.Fatal(err)
	}
	if !verified.Load() {
		t.Fatal("HTTP challenge response was unavailable when the CA validated")
	}
	if files, err := os.ReadDir(dir); err != nil || len(files) != 0 {
		t.Fatal("temporary challenge files remain")
	}
}
