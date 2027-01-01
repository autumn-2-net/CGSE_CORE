CGSE — Compiled Graph Solving Engine / 编译图求解引擎

CGSE 0.6.0 使用新的规划状态 API。只支持按 0.6 接口编译的宿主，不能与仍依赖 0.5 的 GTLCore 混装。
整数搜索、稀疏消元和第 05 轮大题对照见 docs/solver-060.md。
当前主线的求解状态、时间片、算法请求与待办的 GTLCore 迁移见 docs/planning-status.md。
求解运行时最终复核、Expert 修复、定向回归及已知退化见 docs/solver-runtime-audit.md。
第一阶段架构说明、进度接口示例及题库迁移记录见 docs/solver-runtime-review.md。
二进制题库的读取、核验、导出及重新编码见 tests/packed/README.md。
规划、证明、归档与执行的职责边界见 docs/planning-ownership.md。
冻结版验收与已知限制见 docs/planning-acceptance.md。
