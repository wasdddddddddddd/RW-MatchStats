# RW-MatchStats

铁锈战争 RW-HPS / CNKD NEXT 对局战报插件，记录对局信息与可用统计，支持向兼容网站上传战报及回放，并在上传失败时重试。当前版本 1.8.14 为候选版，席位关联与采样需在目标服务器实战验证。

## 构建

需要 JDK 17+、网络及 Gradle Wrapper。自行准备与目标服务器匹配的 `Server-All.jar` 和 `Server-Core.jar` 放入 `libs/`，或传入 `-PrwHpsJar=... -PrwHpsCoreJar=...`，运行 `./gradlew build`。服务器 API 和游戏引擎不随本仓库分发。依赖旧版 API 的插件与核心可能存在二进制不兼容，需实际验证。

## 配置

插件放入服务器 `data/plugins/`。需要网站上传时，在服务器的 `data/config.env` 设置 `RW_API_BASE`（网站根地址）与 `RW_REPLAY_TOKEN`（上传令牌）。令牌不要提交或公开。插件向 `/api/matchstats` 发送数据；该接口由网站实现。按服务器要求更新插件锁。缺失数据不会凭空重建；对局与席位变动需实服核实。

代码以当前仓库中适用的权利人为准；第三方运行时、API 和游戏资源有各自许可，不包含在本仓库中。
