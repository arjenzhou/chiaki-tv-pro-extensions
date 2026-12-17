# Chiaki TV Pro 设备扩展

[Chiaki TV Pro](https://github.com/arjenzhou/chiaki-tv-pro) 的「设置 → 设备扩展」按以下分类管理设备包。各设备目录列出适用条件、功能和限制。

| 目录 | 范围 |
| --- | --- |
| [宿主设备](hosts/) | 运行应用的设备及其内置功能 |
| [游戏手柄](controllers/) | 手柄及其附属输入、反馈和音频能力 |
| [其他外设](peripherals/) | 独立遥控器等外接设备 |

每个设备目录对应一个完整安装包。组件共享包 ID、版本和启停状态，统一下载、更新和移除。设备在本机独立匹配。连接、权限和用户选择决定功能是否生效。

## 版本与预装

- `类型/设备/版本/profile.ctp` 中的数字是整包版本。每次更新使用更大的整数，保留已发布文件。每版只有一份签名规则，禁止可执行内容。
- [签名目录](catalog.v2)绑定每个版本的身份、组件、长度、校验值和最低应用构建号。`minApp` 缺省值为 59。客户端选择兼容的最高版本，更新保留停用状态。
- [预装清单](tools/preinstalled.sha256)固定随应用分发的规则。预装包可离线使用、独立更新或恢复内置版。

- `类型/设备/src/main/provider` 声明驱动入口，`java/` 和 `res/` 提供实现与界面资源。主程序从固定提交编译这些入口，应用内仅加载已验签的规则。新增驱动需要更新应用。

## 维护

使用 Python 3.9 或更高版本和 OpenSSL 3。在仓库根目录验证目录、签名和设备归属。

```sh
python3 -B tools/catalog.py
python3 -B -m unittest discover -s tools
```

规则正文以 `CTPE/1` 开头，使用 ASCII 和 LF，签名覆盖正文末尾的换行。签发完整目录时使用 `python3 -B tools/catalog.py --serial <递增序号> --sign <仓库外的密钥路径>`。发布前再次验证。

在主程序仓库执行 `bash scripts/run-stream-input-replays.sh` 验证组合行为。源码沿用 [AGPL-3.0-only 及 OpenSSL 链接例外](https://github.com/chiaki-ng/chiaki-ng/blob/6837fedc0e6aee74ec8e653669c9794888509d70/LICENSES/AGPL-3.0-only-OpenSSL.txt)。
