# T1 规格快照（TASK-CMP-AI-FILL-05）

来源：T1 交付 `cmp-ai-fill-05/`（r8 复核 PASS 版，SHA256SUMS 校验通过）。
- sample-request.json / sample-response-ok.json / sample-response-empty.json：契约样例
- merge-expected.json：参考归并器八场景逐项期望（T3 验收对照）
- parsed-structure.json：parser-0.5.1 真实解析结果（30 页样本，29 节；S028 无直属块）

同步义务：T1 契约或参考归并器修订时，必须同步本目录并重跑 CmpAiFillMergeTest
（它以本目录的 merge-expected.json 为期望对 Java 归并器逐场景对照）。
