package main

import (
    "context"
    "crypto/sha256"
    "encoding/json"
    "errors"
    "fmt"
    "io"
    "log"
    "net"
    "net/http"
    "net/http/httputil"
    "net/netip"
    "net/url"
    "os"
    "regexp"
    "strconv"
    "strings"
    "sync"
    "time"
)

const configPath = "/routes/routes.json"
const controlSocket = "/run/preview/control.sock"

var previewHost = regexp.MustCompile(`^p-[a-f0-9]{24}\.localhost$`)

type route struct {
    target string
    live context.Context
    revoke context.CancelFunc
    proxy *httputil.ReverseProxy
    transport *http.Transport
}

type gateway struct {
    mu sync.RWMutex
    routes map[string]*route
    dev developmentEndpoint
}

type developmentEndpoint struct {
    ip netip.Addr
    local *net.TCPAddr
}

func configuredDevelopment() (developmentEndpoint, error) {
    ip, err := netip.ParseAddr(os.Getenv("DF_PREVIEW_DEV_IP"))
    if err != nil || !ip.Is4() || !ip.IsPrivate() {
        return developmentEndpoint{}, errors.New("invalid development endpoint")
    }
    addresses, err := net.InterfaceAddrs()
    if err != nil {
        return developmentEndpoint{}, err
    }
    remote := net.IP(ip.AsSlice())
    for _, address := range addresses {
        subnet, ok := address.(*net.IPNet)
        if ok && subnet.Contains(remote) && !subnet.IP.Equal(remote) {
            return developmentEndpoint{ip, &net.TCPAddr{IP: subnet.IP}}, nil
        }
    }
    return developmentEndpoint{}, errors.New("development endpoint is not directly connected")
}

func (dev developmentEndpoint) target(port int) string {
    return netip.AddrPortFrom(dev.ip, uint16(port)).String()
}

func (dev developmentEndpoint) transport() *http.Transport {
    // 探测和代理均绑定项目内网的本地地址，使用宿主预留的数字目的地址。
    dialer := &net.Dialer{LocalAddr: dev.local, Timeout: 5 * time.Second}
    return &http.Transport{DialContext: dialer.DialContext}
}

func (dev developmentEndpoint) newRoute(target string) *route {
    live, revoke := context.WithCancel(context.Background())
    dst := &url.URL{Scheme: "http", Host: target}
    transport := dev.transport()

    proxy := &httputil.ReverseProxy{
        Transport: transport,
        ErrorHandler: func(w http.ResponseWriter, _ *http.Request, _ error) {
            http.Error(w, "preview service unavailable", http.StatusBadGateway)
        },
        Rewrite: func(request *httputil.ProxyRequest) {
            request.SetURL(dst)
            request.Out.Host = request.In.Host
        },
    }
    return &route{target: target, live: live, revoke: revoke, proxy: proxy, transport: transport}
}

func (g *gateway) reload(path, expected string) (string, error) {
    g.mu.Lock()
    defer g.mu.Unlock()
    raw, err := os.ReadFile(path)
    if err != nil {
        return "", err
    }
    digest := fmt.Sprintf("%x", sha256.Sum256(raw))
    if expected != "" && digest != expected {
        return "", errors.New("route snapshot changed")
    }
    var ports map[string]int
    if err := json.Unmarshal(raw, &ports); err != nil || ports == nil {
        return "", errors.New("invalid route snapshot")
    }
    targets := make(map[string]string, len(ports))
    for host, port := range ports {
        if !previewHost.MatchString(host) || port < 1 || port > 65535 {
            return "", errors.New("invalid preview route")
        }
        targets[host] = g.dev.target(port)
    }

    // 保留相同登记的活动请求；删除或改投上游须撤销旧路由上的流。
    next := make(map[string]*route, len(targets))
    for host, target := range targets {
        if current := g.routes[host]; current != nil && current.target == target {
            next[host] = current
        } else {
            next[host] = g.dev.newRoute(target)
        }
    }
    for host, previous := range g.routes {
        if previous != next[host] {
            previous.revoke()
            previous.transport.CloseIdleConnections()
        }
    }
    g.routes = next
    return digest, nil
}

func (g *gateway) ServeHTTP(w http.ResponseWriter, r *http.Request) {
    host, _, err := net.SplitHostPort(r.Host)
    if err != nil {
        host = r.Host
    }
    g.mu.RLock()
    entry := g.routes[strings.ToLower(host)]
    g.mu.RUnlock()
    if entry == nil {
        http.NotFound(w, r)
        return
    }
    ctx, cancel := context.WithCancel(r.Context())
    stop := context.AfterFunc(entry.live, cancel)
    defer cancel()
    defer stop()
    entry.proxy.ServeHTTP(w, r.WithContext(ctx))
}

// CLI 由宿主按容器 ID 调用，Unix socket 只存在于网关私有 tmpfs。
func (g *gateway) control(w http.ResponseWriter, r *http.Request) {
    expected := r.URL.Query().Get("digest")
    if r.Method != http.MethodPost || r.URL.Path != "/reload" || len(expected) != sha256.Size * 2 {
        http.NotFound(w, r)
        return
    }
    digest, err := g.reload(configPath, expected)
    if err != nil {
        http.Error(w, "route snapshot rejected", http.StatusConflict)
        return
    }
    fmt.Fprintln(w, digest)
}

func command(args []string) error {
    if len(args) != 2 {
        return errors.New("expected reload <sha256> or probe <port>")
    }
    switch args[0] {
    case "reload":
        client := &http.Client{Timeout: 6 * time.Second, Transport: &http.Transport{
            DialContext: func(ctx context.Context, _, _ string) (net.Conn, error) {
                return (&net.Dialer{}).DialContext(ctx, "unix", controlSocket)
            },
        }}
        defer client.CloseIdleConnections()
        reply, err := client.Post("http://gateway/reload?digest="+url.QueryEscape(args[1]), "", nil)
        if err != nil {
            return errors.New("gateway control unavailable")
        }
        defer reply.Body.Close()
        body, err := io.ReadAll(io.LimitReader(reply.Body, 128))
        if err != nil || reply.StatusCode != 200 || strings.TrimSpace(string(body)) != args[1] {
            return errors.New("gateway did not apply the requested snapshot")
        }
        fmt.Println(args[1])
    case "probe":
        port, err := strconv.Atoi(args[1])
        if err != nil || port < 1 || port > 65535 {
            return errors.New("invalid development port")
        }
        dev, err := configuredDevelopment()
        if err != nil {
            return err
        }
        // 任意有效 HTTP 响应均可确认监听；不跟随重定向，也不读取响应正文。
        client := &http.Client{Timeout: 5 * time.Second, Transport: dev.transport(), CheckRedirect: func(_ *http.Request, _ []*http.Request) error {
            return http.ErrUseLastResponse
        }}
        defer client.CloseIdleConnections()
        reply, err := client.Get("http://" + dev.target(port) + "/")
        if err != nil {
            return errors.New("development service did not return HTTP")
        }
        reply.Body.Close()
        fmt.Println(reply.StatusCode)
    default:
        return errors.New("unknown gateway command")
    }
    return nil
}

func main() {
    if len(os.Args) > 1 {
        if err := command(os.Args[1:]); err != nil {
            log.Fatal(err)
        }
        return
    }
    dev, err := configuredDevelopment()
    if err != nil {
        log.Fatal(err)
    }
    g := &gateway{dev: dev}
    if _, err := g.reload(configPath, ""); err != nil {
        log.Fatal("invalid initial route snapshot")
    }
    // Docker 在普通重启时会重新挂载私有 tmpfs。
    control, err := net.Listen("unix", controlSocket)
    if err != nil {
        log.Fatal("cannot open private gateway control")
    }
    go func() {
        server := &http.Server{Handler: http.HandlerFunc(g.control), ReadHeaderTimeout: 5 * time.Second}
        log.Fatal(server.Serve(control))
    }()
    server := &http.Server{Addr: "preview-ingress:8080", Handler: g, ReadHeaderTimeout: 5 * time.Second}
    log.Fatal(server.ListenAndServe())
}
