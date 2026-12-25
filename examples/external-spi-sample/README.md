# GridDeck 独立外部扩展示例（`spi_trial`）

本目录演示如何在 **GridDeck 主仓库 `src/main` 之外**，仅依赖编译期接口包 `griddeck-api-<version>.jar`（`com.general000.griddeck.core.spi.*`）构建一个**纯只读、无方块/物品/实体注册物、Java 8 字节码兼容**的独立外部扩展 JAR。

## 设计约束
- **编译期依赖**：仅依赖 `griddeck-api-<version>.jar` 与 Minecraft 1.7.10 运行时自带的 `gson`（`ExtensionMessageHandler` 参数使用 `com.google.gson.JsonElement`），**零引用** `core.host`、`core.util` 或任何 `ext.*`。
- **运行期打包**：**绝不把 `com/general000/griddeck/core/spi/**` 或 `gson` 再打进扩展 JAR**，运行时接口由宿主 `griddeck-<version>.jar` 与服务端唯一提供。
- **安装/升级/卸载生命周期**：将编译产物放入服务端 `mods/` 目录后**重启服务端**生效；已加载后支持 `/gd ext disable spi_trial` 与 `/gd ext enable spi_trial` 运行时启停；卸载需移出 `mods/` 并重启服务端。
- **暴露能力**：
  - 只读 RPC：`ext.spi_trial.summary`（`AccessMode.READ_ONLY`）
  - 只读契约：`spi_trial.ping.v1`（`ExecutionMode.ASYNC`）
  - 零订阅休眠主题：`ext.spi_trial:live`（无订阅者时不调度异步任务）

## 编译与打包（JDK 25 / `--release 8`）

1. 在仓库根目录构建编译期 SPI 接口包：
   ```powershell
   .\gradlew.bat griddeckApiJar -PskipWebBuild --no-daemon
   ```
   产物：`build/libs/griddeck-api-<version>.jar`。

2. 独立编译并打包本示例扩展（将 `<gson.jar>` 替换为本地或服务端 `libraries/com/google/code/gson/.../gson-*.jar`，不把 `griddeck-api` 打入产物）：
   ```powershell
   mkdir build\spi-trial-classes -Force
   javac --release 8 -cp "build\libs\griddeck-api-2.7.2.jar;<gson.jar>" -d build\spi-trial-classes `
     examples\external-spi-sample\src\main\java\com\example\griddeck\sample\SpiTrialExtension.java
   Copy-Item -Recurse -Force examples\external-spi-sample\src\main\resources\* build\spi-trial-classes\
   jar cf build\libs\griddeck-spi-trial-1.0.0.jar -C build\spi-trial-classes .
   ```

3. 校验产物内不含第二份 SPI 类：
   ```powershell
   jar tf build\libs\griddeck-spi-trial-1.0.0.jar
   ```
   预期只包含 `com/example/griddeck/sample/SpiTrialExtension*.class` 与 `META-INF/services/com.general000.griddeck.core.spi.GridDeckExtension`。
