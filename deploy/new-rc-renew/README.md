# 控制入口 IP 证书续签

用 Go 1.26 或更高版本在本目录编译并验证。

```sh
go test ./...
CGO_ENABLED=0 GOOS=linux GOARCH=amd64 go build -trimpath -buildvcs=false -ldflags='-s -w' -o new-rc-renew .
```

生产目录下的 `bin/new-rc-renew --ip <公网IP>` 默认使用同一项目目录的以下路径，也可用 `--state`、`--webroot` 和 `--tls-dir` 指定。HTTP 80 的 `/.well-known/acme-challenge/` 对应项目内的验证目录。

| 内容 | 位置 |
| --- | --- |
| 服务端密钥和证书链 | `tls/key.pem`、`tls/fullchain.pem` |
| 持久的 ACME 账户密钥 | `acme/account.pem`（首次申请时创建） |
| HTTP 验证目录 | `acme/webroot/.well-known/acme-challenge/` |

定时器定期运行同一个服务。已安装证书可信、IP 与密钥均匹配且剩余有效期超过 48 小时时，程序直接退出。进入续签窗口后，它使用 Let's Encrypt 的 `shortlived` 配置提交 IP 订单，通过现有 nginx 响应 HTTP-01，复用本机 ACME 账户和现有服务端私钥。验证新证书的公信链、IP、私钥匹配和有效期后，程序以原子重命名发布新证书链。证书读取方应在后续 TLS 握手中加载更新，或在安装后执行相应的证书重载。[Let's Encrypt 短期证书说明](https://letsencrypt.org/2026/01/15/6day-and-ip-general-availability/)
