package main

import (
    "context"
    "crypto/sha256"
    "errors"
    "fmt"
    "io"
    "net"
    "net/http"
    "net/http/httptest"
    "net/netip"
    "os"
    "path/filepath"
    "testing"
)

func TestSnapshotIdentityAndRevocation(t *testing.T) {
    const first = "p-0123456789abcdef01234567.localhost"
    const second = "p-fedcba9876543210fedcba98.localhost"
    path := filepath.Join(t.TempDir(), "routes.json")
    write := func(snapshot string) string {
        t.Helper()
        if err := os.WriteFile(path, []byte(snapshot), 0600); err != nil {
            t.Fatal(err)
        }
        return fmt.Sprintf("%x", sha256.Sum256([]byte(snapshot)))
    }
    g := &gateway{dev: developmentEndpoint{ip: netip.MustParseAddr("10.240.0.2")}}
    both := write(fmt.Sprintf("{%q:1,%q:65535}", first, second))
    if got, err := g.reload(path, both); err != nil || got != both {
        t.Fatalf("initial snapshot: %q %v", got, err)
    }
    original, removed := g.routes[first], g.routes[second]
    if original.target != "10.240.0.2:1" || removed.target != "10.240.0.2:65535" || original.transport.Proxy != nil {
        t.Fatal("unexpected upstream or forward proxy")
    }
    for _, bad := range []string{`null`, `{"example.com":8080}`, fmt.Sprintf("{%q:0}", first),
        fmt.Sprintf("{%q:65536}", first), fmt.Sprintf("{%q:%q}", first, "elsewhere:80")} {
        if _, err := g.reload(path, write(bad)); err == nil {
            t.Fatalf("accepted invalid snapshot %q", bad)
        }
    }
    next := write(fmt.Sprintf("{%q:1}", first))
    if _, err := g.reload(path, both); err == nil || g.routes[second] != removed {
        t.Fatal("digest mismatch changed a live route")
    }
    if got, err := g.reload(path, next); err != nil || got != next {
        t.Fatal("could not apply verified snapshot", err)
    }
    if g.routes[first] != original || original.live.Err() != nil || removed.live.Err() == nil {
        t.Fatal("revocation must close only the removed route")
    }
    for _, host := range []string{second, first+".example.org", "localhost"} {
        req := httptest.NewRequest(http.MethodGet, "http://"+host+"/reload", nil)
        response := httptest.NewRecorder()
        g.ServeHTTP(response, req)
        if response.Code != http.StatusNotFound {
            t.Fatalf("unknown host %s returned %d", host, response.Code)
        }
    }
}

func TestDevelopmentEndpointRequiresPrivateIPv4(t *testing.T) {
    for _, invalid := range []string{"", "dev", "127.0.0.1", "::1", "192.0.2.2", "10.0.1.2:80"} {
        t.Setenv("DF_PREVIEW_DEV_IP", invalid)
        if _, err := configuredDevelopment(); err == nil {
            t.Fatalf("accepted invalid development endpoint %q", invalid)
        }
    }
}

func TestDevelopmentTransportDoesNotResolveNames(t *testing.T) {
    original := net.DefaultResolver
    net.DefaultResolver = &net.Resolver{PreferGo: true, Dial: func(context.Context, string, string) (net.Conn, error) {
        t.Error("unexpected DNS lookup")
        return nil, errors.New("DNS unavailable")
    }}
    defer func() { net.DefaultResolver = original }()

    service := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
        fmt.Fprint(w, "owned-service")
    }))
    defer service.Close()
    listen := service.Listener.Addr().(*net.TCPAddr)
    dev := developmentEndpoint{netip.MustParseAddr("127.0.0.1"), &net.TCPAddr{IP: listen.IP}}
    agent := dev.newRoute(dev.target(listen.Port))
    defer agent.transport.CloseIdleConnections()
    response := httptest.NewRecorder()
    agent.proxy.ServeHTTP(response, httptest.NewRequest("GET", "http://preview.invalid/test", nil))
    if response.Code != http.StatusOK || response.Body.String() != "owned-service" {
        t.Fatalf("unexpected real upstream response %d %q", response.Code, response.Body.String())
    }
    service.Close()
    client := &http.Client{Transport: dev.transport()}
    defer client.CloseIdleConnections()
    reply, err := client.Get("http://" + dev.target(listen.Port))
    if err == nil {
        io.Copy(io.Discard, reply.Body)
        reply.Body.Close()
        t.Fatal("reached a stopped service")
    }
}
