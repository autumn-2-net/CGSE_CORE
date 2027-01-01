# CGSE 0.5 求解运行时重构与题库迁移

本文保留第一阶段数据。后续修复、冻结代码、定向回归和当前限制见[最终复核](solver-runtime-audit.md)。

本轮以 `7dd2c358` 为对照，生产代码截止 `7c1e1590`。版本仍是 0.5.5。范围包括纯 Java 规划器、宿主可调用的进度接口、离线题库及定向回归。没有同步 GTLCore、修改存档格式或替换生产环境的 JAR。

## 七项改动

| 范围 | 实现及不变量 | 主要测试 |
| --- | --- | --- |
| 调度与统计 | `AnytimeQueue` 用可运行的外层竞争者计算服务份额。等价排名共享一份，独立分支保留自己的游标。嵌套调用继承剩余服务量，退役队列保留结算所需的原始竞争关系，迟到的回执只结算一次。 | `AnytimeFocusTest`、`AnytimeTopologyTest`、`CountQueueRetirementTest`、`PlanningDispatchAccountingTest` |
| 任务生命周期 | `TaskTransition` 一次返回 `RUNNABLE`、`YIELDED`、`WAITING` 或 `FINISHED`。等待者持有独立通知。取消通知、取消订单和最后一个并行任务释放资源分开处理。旧 `Work.advance` 仍可用。 | `SchedulerTransitionTest`、`SchedulerWaitRegistrationOwnershipTest`、`SchedulerRetirementBoundaryTest`、`CountTreeDrainTest` |
| 协作 | `TaskGroup` 管依赖、输入版本与租用期。首次有效父代可以直接交给布局、局部交换及图搜索。可替代快照和逐条事件走不同的通道。消费者各自推进，独占交接只转移一次可变状态，退出后释放最后一份引用。 | `TaskGroupTest`、`CountPackingServicesTest`、`CountCooperationTest` |
| 算法服务 | `CountAlgorithm`、`CountSeparation`、`CountPackingTasks`、`GraphSourceFrontier` 等拆开服务标识、执行状态和停用入口。必需的原坐标还原、验证和基础运算不能用消融开关跳过。 | `CountViewServicesTest`、`CountServiceLifecycleTest`、`GraphServiceIsolationTest`、`CapturedServiceIsolationTest` |
| 整数与生产排程 | `CountBranchRole` 和有类型的拒绝续点保存候选的提出者。`CountWitnessReplay`、`GraphProposalReview`、`GraphDeliveryReview` 分开还原、资金核算和回放。源搜索可以读取通过验证的路线，仍以自己的库存、种子和完整域为准。 | `CountProducerTransferTest`、`SupportRelayTest`、`GraphBootstrapInventoryTest`、`FixedProgramAssemblyTest` |
| 方案与证明 | `PlanChannel` 保留独立的原库存结论和已核实的方案。局部否定不外推。原库存无解与条件性补料可以同时成立。补料和种子证据只在适用范围内合并。宿主可提前看到结果。 | `PlanChannelSeedJoinTest`、`PublicationBoundaryTest`、`ProgressiveSubmissionTest`、`ReusableProofReview` |
| 内存与布局 | `WorkspaceLedger` 在申请获批后更新峰值。`CountDomainSearch` 按构造进度计入有限域行。`ExactLinearProgram` 复用不可变有序系数对。`GraphCompiler` 的可选目录索引同一时刻只有一个构建者。 | `GlobalPlanningMemoryTest`、`CatalogBudgetTest`、`SparseRowConstructionTest`、`CountDomainEncodingTest` |

各服务的准入、输入、结束条件、可共享数据及证明范围详见[图规划](graph-services.md)、[整数搜索](integer-services.md)和[背包搜索](packing-services.md)。[规划职责](planning-ownership.md)和[工作量归属](anytime-work-ledgers.txt)说明通用规则。

### 调度层和数学层如何协作

1. 编译器保留原始绑定、可逆坐标与惰性索引。实际生成的约束、见证和冲突来自相应的模型视图。某个视图拿不到可选索引时可以继续原来的遍历。
2. 算法拥有搜索位置。运行时按已经消耗的服务和就绪状态派发，结合剩余时间片、可用工作量、内存与实际并行机会决定宽度。等待期间不累积空闲红利，已经透支的服务不会因唤醒而抹去。共享组内的可变游标串行迁移，独立任务组和分区可以并行。
3. 整数向量只能提出候选。回放检查选中配方、可替代输入、库存、启动量、归还和产出。某个次序失败可以触发重新分配。只有能排除整个计数区域的证据才可反馈成计数禁区。缺料路线可提示新的上游绑定，补入物料和局部证明不随提示转移。
4. 已验证方案先发布。改进策略另行竞争，改变次序、计数或绑定后独立核验。已有可行兄弟方案不因主候选失败而删除。按目标比较的展示偏好与安全支配分开。保留一个候选不会自动重启搜索。任务退役、释放缓存和耗尽预算都不能产生无解证明。

仍有状态机负责不可分割的数学步骤和宿主调用兼容。按相同文件比较，`GraphPlanningWork` 从 3,943 行到 3,375 行，`IntegerCountBranch` 从 2,371 到 2,153，`PlanningBudget` 从 1,492 到 1,259，`CountPackingPopulation` 从 775 到 591。整个生产目录净增约 3,700 行，主要用于服务边界、派发、观测和资源所有权。后续维护应同时关注总复杂度。

## 宿主如何读取进度

`request` 是原有的 `RequestPlanningWork<K>`，`budget` 与它使用同一账户。以下调用展示典型用法。详细跟踪应在创建请求前启用。

```java
// Set up the budget before creating the request.
budget.enableAlgorithmMetrics();
// After request construction, submit it once.
var source = request.updates();
var job = scheduler.submitProgressive(request, budget);

// In the host update loop, read without advancing the search.
var snapshot = job.poll();
var status = snapshot.status();
var previewOrDelivery = snapshot.plan(); // May be null even at completion.
boolean stockClosed = status.proof() == PlanningStatus.Proof.INFEASIBLE;
boolean finished = status.run() == PlanningStatus.Run.FINISHED;
var cause = status.stop();

// On a thread allowed to wait for completion.
var result = job.join();
var timing = job.timing();
var changes = budget.algorithmMetrics().changes().stream()
        .filter(change -> change.channelId() == source.channelId()).toList();
```

- 仍可使用同步接口或 `scheduler.submit(...).get()`。同一个可变请求不能提交两次。读取早期方案不会预留物品或停止搜索，实际提交时仍须核对网络。取消后句柄不交付方案。
- `poll()` 将搜索、完成、受限停止、取消和异常分开。结束时可能没有可用方案，受限停止可携带已发出的证据。状态迁移见 [求解状态与宿主迁移](planning-status.md)。无证据和原库存无解含义不同。
- `timing()` 以请求创建为起点，记录首次验证、首次可见、首次原库存可执行、最后方案改进、内核返回、宿主首次取到方案和最终接收。未发生的时间为 -1。宿主不轮询时首次接收可晚于首次可见。
- 发布版本号只在同一 `channelId` 内递增。该标识只用于当前进程诊断，未启用跟踪时为 0。外层和局部搜索可能各有一个版本 1。`improved` 和 `newOriginalProof` 独立，避免把仅增加证明误计成另一次方案改进。
- 每个独立尝试保留自己的预算和统计。关闭详细诊断时不会创建算法实例历史。详表包含算法名、实例、独占工作量、调度服务量、CPU 时间、就绪和依赖等待、峰值、首次验证和事件数。CPU 计时不可用时返回 -1。

### 计费核对

`WorkLedger` 为搜索与编译分别记录尝试、获批和拒绝的最小单位，16 个单位为 1 work。只有获批部分可执行。兼容性汇总按请求向上取整，遇到整体拒绝的操作可能高于上限。检查硬上限要使用获批值。调度服务、包装转交和选择时间不能再记入实际 work。所有并行回执结算后，按实例累加独占值再加未归属值，应等于订单总量。请求峰值、每次访问的增量峰值和 JVM 分配量不能相加。

## 对照结果与局限

Java 17，同题、同配方顺序、同工作量上限、无求解时限。工作量是逐单记录相加，峰值是该组单笔最高记账值。原库存交付、原库存无解、未决三个数互斥。附有补料的方案单独统计，它可以与无解结论或未决状态并存。独立回放检查交付和备选的物料来源、库存与执行顺序。

### 新题库定向样本

每单 256 MiB。下表按基线和候选顺序列出。四工作线程争用同一限额。并行轨迹有波动，表中记录其中一次。

| 样本与上限 | 交付 / 无解 / 未决 | 有补料单 | 搜索 work | 编译 work | 峰值字节 |
| --- | --- | --- | --- | --- | --- |
| 22 题，100 万，同步 | 14 / 4 / 4，持平 | 6，持平 | 8,231,535 → 8,194,270 | 361,338 → 342,838 | 58,659,595，持平 |
| 22 题，100 万，4 线程 | 14 / 4 / 4，持平 | 6，持平 | 8,229,033 → 8,108,171 | 368,829 → 349,153 | 58,082,386，持平 |
| 60 题，25 万，同步 | 33 / 14 / 13 → 33 / 15 / 12 | 18 → 19 | 6,832,978 → 6,835,049 | 589,596 → 592,757 | 60,322,007 → 33,325,354 |

- 22 题的未决项为 `S043003`、`K010009`、`E000075`、`E050000`。同期双线程也为 14 / 4 / 4。60 题中 `K036163` 新确认原库存无解，附带已核验补料。其他题的判定和账单相同。部分题参与了诊断，这两组用于回归，不能当作新的泛化准确率。
- 22 题连续四轮，同一个 JVM 内每单新建目录和预算。在增加诊断通道标识前，常规统计模式下同步累计 8.84 → 8.65 秒，四线程 9.36 → 9.84 秒。各有 56 次记录到首次验证，合计分别为 2.10 → 2.15 秒、2.37 → 2.42 秒。另用相同的无统计驱动对照，同步 10.23 → 8.99 秒，四线程 9.09 → 9.41 秒。计时包含冷启动和系统噪声，四线程在这组小单上没有稳定提速。
- 22 题降至 10 万 work，同步和四线程均为 11 / 4 / 7。开关详细统计后逐题核对判定、账单、搜索、编译和记账峰值，均一致。同步 777 个实例、108 个服务名，四线程 797 个实例、109 个服务名。两个账本均无未归属工作，27 条变更均能匹配具体来源。详细统计有额外 CPU 开销，在生产环境按需开启。

### 其他面板

| 对照 | 结果和取舍 |
| --- | --- |
| 2,800 个替代输入、共享库存及上游补给模型，8,000 或 12,000 work | 两版均有 2,172 个原库存交付。其余 628 个按三条资源割独立核对，主账单数量、单种补入或证明未达预期的样本从 6 降至 0。搜索 3,079,294 → 2,749,615，峰值 1,140,922 → 678,016 字节。 |
| 28 个公开多维背包模型，6,000 万 work，256 MiB | 两版均 28/28 有独立见证。搜索 303,059,334 → 255,530,952，11 题下降、17 题增加。峰值 156,944,105 → 162,089,660 字节。`mknapcb6_20` 增加 13,662,584 work。`mknapcb9_10` 减少 35,181,337 work。 |
| 52 个历史模型，150 万 work，256 MiB，1 个调度线程 | 48 个交付、3 个缺料、1 个不完整，逐单状态、原库存证明标志及补料总量一致。编译 56,014 → 53,331，搜索 5,276,718 → 5,395,914，峰值均 17,430,865 字节。 |
| 480 次物理分配消融，64 至 32,768 work | 分配子任务独立成功数 281 → 308，集成入口仍为 372。不能把局部新增数重复算入订单收益。 |
| 512 条链式配方，8 个交错的索引使用者 | 构建成本 12,296 → 1,537。请求同时占用的最大记账值 4,935,552 → 1,132,544 字节。搜索值均为 82,144。8 个使用者通过交错推进模拟重叠。 |

### 排查中实际遇到的退化

- `E000300` 曾在 100 万预算下从可执行变成未决。让原库存分支读取验证过的路线提示后恢复了交付。仍须以实际绑定重新核算，不能按同名配方借用原计划的资金或证明。
- `S000854` 的有限域建模曾在生成行前记入大块预留。基线峰值 4,808,982，中间版 93,322,317，按行申请后 8,487,013 字节。该单仍未决，峰值仍高于基线。相同构行微测中，提前让出时的线程堆分配中位数从 1,577,008 降至 228,320 字节，完整构行从 32,784,136 降至 20,548,536 字节。
- 52 单中 `d3e73131` 和 `fa4a143c` 分别多用 80,422 和 56,780 work。前者的局部整数候选出现在 397,278 work，外层接收在 398,217。后者的成对交换在 362,046 work 交付。额外成本主要发生在找到可用整数候选之前。应继续比较视图竞争及分配顺序，不能依据某次赢家永久关掉其他视图。
- 原先内部队列在任务完成时可能先销毁竞争关系，导致末次回执的服务量归零。修正后，48 个非强制整数模型的搜索合计从中间版本 325,258 回到基线 316,475。一个外层服务内套多个等价视图仍只获得一个外部份额。

两组 Java 探针中的 CPU 和墙钟时间单独报告。28 题的求解线程 CPU 合计 8.41 → 7.00 秒，墙钟 41.84 → 44.11 秒。52 单的存活线程 CPU 合计 2.47 → 2.45 秒，墙钟 30.99 → 28.75 秒，JVM 累计分配约 1.02 → 1.04 GB。这些短测是在有限 CPU 亲和性和共享机器上分批完成的，CPU 统计受线程存活和计时粒度影响。单题和整组的收益方向可能不同。

## 二进制题库与复现

[CGPK 格式及命令](../tests/packed/README.md)包含索引、标签、原始字段、编码、导出与独立核验说明。原始传输 ZIP 和其中的临时还原程序都不在运行依赖里。Python 3.10 以上的标准库即可读写。

| 迁移项 | 迁移前 | 入库数据 |
| --- | ---: | ---: |
| 原题、采集样本及证据，23,676 个文件 | 678,394,833 字节 | 3 卷共 61,637,280 字节 |
| 新增 200,000 题、20 份目录及参考答案 | 644,846,899 字节的解码内容 | 7 卷共 101,425,972 字节 |
| 两个临时传输包合计 | 137,951,159 字节 | 同一组 7 卷，减少 26.48% |

新题输入和目录占 66,980,068 字节，独立答案占 34,445,904 字节。原题导出与原始 Git 对象逐一匹配。新题逐条核对顺序、物料、库存与配方，按原始逻辑流重建七卷后逐字节一致。以 `git pack-objects` 对单棵树单独打包，基线 259,385,826 字节，加入新题和重构后的 `8dc798b9` 为 172,102,290 字节。历史提交仍保留所有旧对象，已有克隆的 `.git` 不会因此缩小。

**题库核验和求解率分开计算。** 已回放全部 200,000 份参考执行序列，原库存可执行 156,350 份，原库存无解并附条件补料 43,650 份。原审查程序还核对了 50,000 条强制分拆证书。1,000 个重叠 ID 只作引用。仓库自带检查器对强制分拆附注检查归属和数量，其余判定与执行单独核验。求解器定向抽题时，Java 只收到模型，在 Java 进程退出后才由 Python 对照答案。

在仓库根目录按[分卷说明](../tests/packed/README.md#blind-planner-sample)编译测试驱动得到 `$classes` 后，可以复跑这两组固定输入。

```powershell
python tests/benchmarks/packed_orders.py --cp $classes --judge --work 1000000 --mib 256 --workers 0 --ids tests/benchmarks/panels/v2-small.txt
python tests/benchmarks/packed_orders.py --cp $classes --judge --work 1000000 --mib 256 --workers 4 --ids tests/benchmarks/panels/v2-small.txt
python tests/benchmarks/packed_orders.py --cp $classes --judge --work 250000 --mib 256 --workers 0 --ids tests/benchmarks/panels/v2-mixed.txt
python tests/benchmarks/packed_orders.py --cp $classes --judge --work 100000 --workers 4 --profile build/small-trace --ids tests/benchmarks/panels/v2-small.txt
```

历史对照编译 `7dd2c358` 的生产源码，测试驱动使用 `d7ca9ec6` 的 `PackedOrders.java`，保留相同原始输入和独立回放工具。该旧驱动只支持常规统计。对照组和候选组各起独立 JVM。需要测连续订单时将输入 ID 文件按顺序重复四次，保持每次调用的进程数量一致。

## 检查范围

- Gradle 8.8 离线构建 `jar testClasses viewJar` 通过。Java 17 直接编译 563 个生产文件及 1,330 个测试与辅助文件，定向运行 175 个核心测试和 `ReusableProofReview`，均通过。后者含 600 个独立对照。Python 工具测试通过 33 个。用旧核心编译的宿主调用探针在新核心执行通过，旧版 202 个对外可见类型的 3,458 个签名均在。
- 在只有 Git 跟踪内容的目录中检查标准测试入口。抽取三道历史图题和三道整数题，100 万 work 内图题全部返回经核验结果，一道整数题完成，另两道为资源耗尽。来源为 `UNKNOWN` 的图题给出了可执行方案，原题标签保留。
- 未执行全量求解回归，也没有启动游戏、推送、发布或更换宿主核心。新题仅对参考证据做了全量核验。要评估实际游戏收益，还须在宿主接入渐进式读取后对照大额订单、网络变化和首次可见时间。
