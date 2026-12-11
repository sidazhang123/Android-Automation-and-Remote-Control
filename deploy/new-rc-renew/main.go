// Renew the public controller's IP certificate using nginx's HTTP challenge directory.
package main

import (
	"bytes"
	"context"
	"crypto"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"encoding/pem"
	"errors"
	"flag"
	"fmt"
	"log"
	"net"
	"os"
	"path/filepath"
	"regexp"
	"time"

	"golang.org/x/crypto/acme"
)

const renewalWindow = 48 * time.Hour

func main() {
	executable, err := os.Executable()
	if err != nil {
		log.Fatal(err)
	}
	// The production layout keeps this program in <project>/bin.
	root := filepath.Dir(filepath.Dir(executable))
	addr := flag.String("ip", "", "IP address on the controller certificate")
	state := flag.String("state", filepath.Join(root, "acme"), "directory for the persistent ACME account key")
	webroot := flag.String("webroot", filepath.Join(root, "acme", "webroot"), "nginx HTTP-01 webroot")
	tlsDir := flag.String("tls-dir", filepath.Join(root, "tls"), "directory containing fullchain.pem and key.pem")
	flag.Parse()
	ip := net.ParseIP(*addr)
	if ip == nil {
		log.Fatal("a valid --ip is required")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Minute)
	defer cancel()
	changed, err := renew(*tlsDir, ip, time.Now(), nil, func() ([][]byte, error) {
		return issue(ctx, ip, *state, *webroot, *tlsDir)
	})
	if err != nil {
		log.Fatal(err)
	}
	if changed {
		log.Print("new certificate installed")
	} else {
		log.Print("current certificate is outside its renewal window")
	}
}

func verifiedLifetime(certPEM, keyPEM []byte, ip net.IP, now time.Time, roots *x509.CertPool) (time.Duration, error) {
	pair, err := tls.X509KeyPair(certPEM, keyPEM)
	if err != nil {
		return 0, err
	}
	leaf, err := x509.ParseCertificate(pair.Certificate[0])
	if err != nil {
		return 0, err
	}
	intermediates := x509.NewCertPool()
	for _, der := range pair.Certificate[1:] {
		cert, err := x509.ParseCertificate(der)
		if err != nil {
			return 0, err
		}
		intermediates.AddCert(cert)
	}
	_, err = leaf.Verify(x509.VerifyOptions{
		DNSName: ip.String(), Roots: roots, Intermediates: intermediates, CurrentTime: now,
	})
	return leaf.NotAfter.Sub(now), err
}

func renew(tlsDir string, ip net.IP, now time.Time, roots *x509.CertPool, obtain func() ([][]byte, error)) (bool, error) {
	certPath := filepath.Join(tlsDir, "fullchain.pem")
	keyPath := filepath.Join(tlsDir, "key.pem")
	keyPEM, err := os.ReadFile(keyPath)
	if err != nil {
		return false, err
	}
	current, err := os.ReadFile(certPath)
	if err != nil && !errors.Is(err, os.ErrNotExist) {
		return false, err
	}
	if left, err := verifiedLifetime(current, keyPEM, ip, now, roots); err == nil && left > renewalWindow {
		return false, nil
	}
	chain, err := obtain()
	if err != nil {
		return false, err
	}
	var full bytes.Buffer
	for _, der := range chain {
		if err := pem.Encode(&full, &pem.Block{Type: "CERTIFICATE", Bytes: der}); err != nil {
			return false, err
		}
	}
	// Reuse the existing TLS key. One rename publishes a matched pair to both
	// HTTPS and TURN/TLS readers. Recheck against the live key before committing.
	liveKey, err := os.ReadFile(keyPath)
	if err != nil {
		return false, err
	}
	left, err := verifiedLifetime(full.Bytes(), liveKey, ip, now, roots)
	if err != nil {
		return false, fmt.Errorf("issued certificate failed verification: %w", err)
	}
	if left <= renewalWindow {
		return false, errors.New("issued certificate would already require renewal")
	}
	tmp, err := tempFile(tlsDir, full.Bytes(), 0644)
	if err != nil {
		return false, err
	}
	defer os.Remove(tmp)
	if err := os.Rename(tmp, certPath); err != nil {
		return false, err
	}
	return true, nil
}

func tempFile(dir string, content []byte, mode os.FileMode) (string, error) {
	f, err := os.CreateTemp(dir, ".renew-*")
	if err != nil {
		return "", err
	}
	if _, err = f.Write(content); err == nil {
		err = f.Chmod(mode)
	}
	if err == nil {
		err = f.Sync()
	}
	if closeErr := f.Close(); err == nil {
		err = closeErr
	}
	if err != nil {
		os.Remove(f.Name())
		return "", err
	}
	return f.Name(), nil
}

func signer(keyPEM []byte) (crypto.Signer, error) {
	b, _ := pem.Decode(keyPEM)
	if b == nil {
		return nil, errors.New("invalid PEM private key")
	}
	switch b.Type {
	case "EC PRIVATE KEY":
		return x509.ParseECPrivateKey(b.Bytes)
	case "RSA PRIVATE KEY":
		return x509.ParsePKCS1PrivateKey(b.Bytes)
	case "PRIVATE KEY":
		k, err := x509.ParsePKCS8PrivateKey(b.Bytes)
		if err != nil {
			return nil, err
		}
		if s, ok := k.(crypto.Signer); ok {
			return s, nil
		}
	}
	return nil, errors.New("unsupported private key")
}

func accountKey(dir string) (crypto.Signer, error) {
	path := filepath.Join(dir, "account.pem")
	read := func() (crypto.Signer, error) {
		b, err := os.ReadFile(path)
		if err != nil {
			return nil, err
		}
		return signer(b)
	}
	if key, err := read(); !errors.Is(err, os.ErrNotExist) {
		return key, err
	}
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return nil, err
	}
	der, err := x509.MarshalECPrivateKey(key)
	if err != nil {
		return nil, err
	}
	tmp, err := tempFile(dir, pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: der}), 0600)
	if err != nil {
		return nil, err
	}
	defer os.Remove(tmp)
	// Only publish a complete account key; concurrent first runs reuse the winner's key.
	if err := os.Link(tmp, path); errors.Is(err, os.ErrExist) {
		return read()
	} else if err != nil {
		return nil, err
	}
	return key, nil
}

func issue(ctx context.Context, ip net.IP, state, webroot, tlsDir string) ([][]byte, error) {
	rawKey, err := os.ReadFile(filepath.Join(tlsDir, "key.pem"))
	if err != nil {
		return nil, err
	}
	leafKey, err := signer(rawKey)
	if err != nil {
		return nil, err
	}
	csr, err := x509.CreateCertificateRequest(rand.Reader, &x509.CertificateRequest{IPAddresses: []net.IP{ip}}, leafKey)
	if err != nil {
		return nil, err
	}
	key, err := accountKey(state)
	if err != nil {
		return nil, err
	}
	client := &acme.Client{Key: key, DirectoryURL: acme.LetsEncryptURL, UserAgent: "new-rc-renew"}
	if _, err := client.Register(ctx, &acme.Account{}, acme.AcceptTOS); err != nil && !errors.Is(err, acme.ErrAccountAlreadyExists) {
		return nil, err
	}
	order, err := client.AuthorizeOrder(ctx, acme.IPIDs(ip.String()), acme.WithOrderIssuanceProfile("shortlived"))
	if err != nil {
		return nil, err
	}
	for _, u := range order.AuthzURLs {
		auth, err := client.GetAuthorization(ctx, u)
		if err != nil {
			return nil, err
		}
		if auth.Identifier.Type != "ip" || !net.ParseIP(auth.Identifier.Value).Equal(ip) {
			return nil, errors.New("unexpected ACME authorization identifier")
		}
		if auth.Status != acme.StatusValid {
			if err := authorizeHTTP(ctx, client, auth, webroot); err != nil {
				return nil, err
			}
		}
	}
	if _, err := client.WaitOrder(ctx, order.URI); err != nil {
		return nil, err
	}
	certs, _, err := client.CreateOrderCert(ctx, order.FinalizeURL, csr, true)
	return certs, err
}

var safeToken = regexp.MustCompile(`^[A-Za-z0-9_-]+$`)

func authorizeHTTP(ctx context.Context, client *acme.Client, auth *acme.Authorization, webroot string) error {
	for _, c := range auth.Challenges {
		if c.Type != "http-01" || !safeToken.MatchString(c.Token) {
			continue
		}
		response, err := client.HTTP01ChallengeResponse(c.Token)
		if err != nil {
			return err
		}
		dir := filepath.Join(webroot, ".well-known", "acme-challenge")
		tmp, err := tempFile(dir, []byte(response), 0644)
		if err != nil {
			return err
		}
		defer os.Remove(tmp)
		tokenPath := filepath.Join(dir, c.Token)
		if err := os.Link(tmp, tokenPath); err != nil {
			return err
		}
		defer os.Remove(tokenPath)
		if _, err := client.Accept(ctx, c); err != nil {
			return err
		}
		_, err = client.WaitAuthorization(ctx, auth.URI)
		return err
	}
	return errors.New("missing HTTP-01 challenge")
}
