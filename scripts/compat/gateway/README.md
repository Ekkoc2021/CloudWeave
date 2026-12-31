# 第 86 阶段 · Windows 网关契约验证

在项目根目录执行。需要 Python 3.10+ 和已校验的 Nginx Windows 可执行文件，Python 不需要第三方库。

```powershell
python -B scripts/compat/gateway/verify.py "D:/tools/nginx-1.28.3/nginx.exe"
```

脚本只绑定本机环回地址，临时创建一个 Nginx 进程和两个合成 HTTP 上游。脚本运行时使用随机端口、随机测试身份和独立临时目录，结束时只回收本次启动的服务。模板仅覆盖运行接口的最小请求头集合，不能直接替换正式网关配置。

## 本次实际验证

| 场景 | 验收依据 | 实测 |
|---|---|---|
| 发起专线问答 | 后端收到原始中文 JSON、查询参数、Authorization 和幂等键。请求号由网关生成，后端不接收外部事务号和伪造的项目标识 | 202，通过 |
| SSE 断点续读 | 上游等客户端收到第一帧后才发最后一帧，客户端校验完整字节与 Last-Event-ID | 200，通过 |
| 后端已收到写入后断开连接 | 原请求仅抵达主上游一次，备用上游没有收到请求 | 502，通过 |

第三项只证明这个网关不会自动重放。调用方收到 502 后仍需按幂等键查证业务是否已生效。

使用 [Nginx 官方 Windows 1.28.3 发行包](https://nginx.org/download/nginx-1.28.3.zip)、[分离签名](https://nginx.org/download/nginx-1.28.3.zip.asc) 与[官方公布的签名公钥](https://nginx.org/keys/arut.key)。GnuPG 返回 VALIDSIG，签名指纹为 `43387825DDB1BB97EC36BA5D007C8D7C15D87369`。ZIP 的 SHA-256 为 `aad7bf75d669ece7671688bfdf35f1093d6a30d2e62469405f4d55d8d82d5fd3`。

Windows 临时目录可能包含 8.3 短路径。脚本展开目录名并预建 temp 和 logs，先运行 `nginx -t`，再启动服务。[Windows 版的官方限制](https://nginx.org/en/docs/windows.html) 仍然适用。此验证不覆盖真实应用、TLS、服务摘除和容量评估。
