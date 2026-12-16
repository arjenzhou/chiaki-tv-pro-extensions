# Chiaki TV Pro 设备扩展

[主程序](https://github.com/arjenzhou/chiaki-tv-pro)通过「设置 → 设备扩展」读取[签名目录](catalog.v1)。需要带扩展管理器的版本，tcl.20 及之前的版本不读取这里的文件。

| 类型 | 扩展 | 交付方式 |
| --- | --- | --- |
| 手柄 | [DualSense 和 Edge](controllers/dualsense/) | 随应用预装，可离线使用 |
| 遥控器 | [RC901A B1](remotes/rc901a-b1/) | 在应用内下载 |
| 内置指针 | [gIrTouch_Mouse](pointers/girtouch-mouse/) | 在应用内下载 |
| 网络 | [MT9655 指定固件的 Wi-Fi Direct 对照](network/mt9655-direct-listen/) | 在应用内下载，网络操作需单独开启 |

## 目录与适用范围

每类扩展一个目录，每个扩展一个子目录。版本号从 1 开始递增，旧版本保持不变。例如 `remotes/rc901a-b1/1/profile.ctp`。同一遥控器可以搭配不同品牌的电视。设备识别、冲突检查、授权和最终输出均在本机完成。

扩展包含声明式设备特征、受限的行为参数和签名。主程序提供各类型的执行接口。全新的硬件协议需要先在宿主中实现相应的独立驱动。目录不能下发可执行代码、脚本、任意蓝牙报文或系统权限。

## 维护与验证

每个文件首行是 P-256 SHA-256 签名的十六进制 DER 编码，后续正文采用 ASCII 和 LF。签名覆盖正文和末尾换行。目录同时约束类型、目录名、版本、显示名称、文件长度和 SHA-256。应用内固定公钥，更新公钥需要发布兼容的主程序。

使用 Python 3.9 以上和 OpenSSL 3 运行以下检查。

```sh
python3 -B tools/catalog.py
python3 -B -m unittest discover -s tools
```

贡献新规则时提交新版本的未签名正文和设备适用范围。维护者审核后以仓库外的密钥运行 `python3 -B tools/catalog.py --serial <递增的目录版本> --sign <密钥路径>`。已有签名会先校验，只有新增的未签名文件会签名。提交前应确认旧版本未修改、测试通过、没有用户数据和密钥。

设备规则不采集地址、账号、配对信息或使用记录。下载会连接 GitHub 的文件服务。
