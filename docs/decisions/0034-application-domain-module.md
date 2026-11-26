# ADR-0034 将 Run 领域规则并入 Application 模块

[ADR-0031](0031-retire-workflow-runtime.md) 退役旧流程时保留了四个 Maven 模块。此后 Domain 模块只包含 `RunState`。Application 的调度逻辑与 Infrastructure 的持久化适配器都使用这个枚举。

后端构建三个 JAR。Application 持有纯领域规则、用例和端口。Infrastructure 依赖 Application 并实现其端口。App 依赖这两个模块，负责 Spring 装配及 HTTP 入口。Application 和 Infrastructure 的 Maven Enforcer 规则继续检查反向依赖。

`RunState` 保留原 Java 包名、枚举值与前台占用语义，由 Application JAR 提供。现有调用方沿用原有类型，SQLite 中保存的状态名称仍按同一枚举解释。三个保留模块沿用原有 Maven 坐标；可执行应用通过原入口发布。
