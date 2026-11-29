package com.superagent.skills;

import com.superagent.api.skill.SkillRequest;

import java.util.List;

/**
 * The writing flow's built-in genre packs and the standards they share, seeded into each company's skills (once,
 * under their own marker, so a company that already had the examples gets them too). A genre pack is a skill whose
 * text starts with a configuration block the platform reads; the rest is for the models. Built in: they can be edited
 * and switched off, not deleted or renamed.
 */
public final class GenreSeeds {

    public static final String RESEARCH = "技术调研", DESIGN = "技术方案", WECHAT = "公众号文章", GENERAL = "通用长文",
            DIAGRAMS = "技术画图规范（统一分层卡片风格）", PLAIN = "去 AI 味写作规范", EVIDENCE = "证据与引用规范";

    /** The ones the platform looks up by name: built in, so they can't be deleted or renamed (see SkillService). */
    public static final java.util.Set<String> BUILT_IN = java.util.Set.of(RESEARCH, DESIGN, WECHAT, GENERAL, DIAGRAMS, PLAIN, EVIDENCE);

    /** The machine-readable word list the platform's checks read (entries from the polish note, section 3). */
    public static final String LEXICON = """

            ## 平台词表（平台检查读取，改词条可以，别删这一段）
            ```lexicon
            [banned]
            值得注意的是
            需要指出的是
            需要强调的是
            不可忽视的是
            赋能
            抓手
            打通
            助力
            深耕
            全方位
            多维度
            随着时代的发展
            在当今
            当前时代
            众所周知
            不难发现
            毋庸置疑
            显而易见
            大家都知道
            综上所述
            总而言之
            概括来说
            由此可见
            总的来说
            不可否认
            日新月异
            致力于
            彰显
            凸显
            深远影响
            里程碑
            新篇章
            历史意义
            战略价值
            重要意义
            至关重要
            深入探讨
            高效便捷
            保驾护航
            赋能未来
            美好愿景
            未来可期
            任重道远
            前景广阔
            拭目以待
            希望这对你有帮助
            如需进一步了解请随时告知
            当然可以！
            非常感谢你的问题
            内容仅供参考
            以上仅代表个人观点
            让我们深入了解
            让我们一起
            以下是你需要知道的
            话不多说
            一站式
            无缝衔接
            颗粒度
            底层逻辑
            闭环
            织就
            画卷
            璀璨
            扮演着重要的角色
            发挥着重要作用
            具有重要意义
            首先，
            其次，
            最后，
            一方面
            另一方面
            delve
            tapestry
            in today's fast-paced world
            [patterns]
            不仅(?:仅)?[^，。；\\n]{0,24}[，,]?(?:更是|而且更|还是)
            不仅仅是[^，。；\\n]{0,24}[，,]?(?:更是|而是)
            不只是[^，。；\\n]{0,24}[，,]?而是
            真正的问题不是[^，。；\\n]{0,24}[，,]?而是
            ，(?:体现了|彰显了|凸显了)
            尽管面临挑战[^。]{0,12}但前景
            但这并不意味着
            你还在等什么
            答案就是
            [vague]
            提升性能
            提高性能
            提升效率
            提高效率
            增强可扩展性
            提升可扩展性
            提高可扩展性
            优化体验
            提升体验
            降低成本
            显著提升
            显著增强
            大幅提升
            大幅降低
            显著降低
            极大提升
            明显改善
            有效解决
            增强稳定性
            提升稳定性
            增强可靠性
            提高可维护性
            提升可维护性
            增强灵活性
            ```
            """;

    public static final List<SkillRequest> ALL = List.of(
            pack(RESEARCH, "写技术调研、选型对比、可行性分析时使用：问题和决策点、评估维度、候选方案、有依据的对比、验证、结论。", """
                    ---
                    genre: tech-research
                    research: investigate
                    needs_repo: false
                    word_range: [3000, 20000]
                    required_sections:
                      - [问题和决策点, 决策点]
                      - [评估维度]
                      - [候选方案]
                      - [对比]
                      - [验证, 实验]
                      - [结论, 推荐]
                      - [风险, 未覆盖]
                    checks: [code_refs, evidence_ids, numbers, mermaid, concreteness, banned_phrases, links]
                    reviewers: [architect, verifier, implementer]
                    weights: 技术文章
                    max_open_questions: 5
                    standards: [技术画图规范（统一分层卡片风格）, 去 AI 味写作规范, 证据与引用规范]
                    ---
                    ## 这份文档是干什么的
                    读的人要在几个方案里做选择，或判断一件事值不值得做。他读完要能回答：选哪个、为什么、什么情况下不该选。
                    调研不是资料汇编：每个结论背后都要有查得到的依据（证据日志里的编号），没有依据的写成「未验证」。

                    ## 调研怎么做（研究这一步）
                    1. 先写下要做的决策：「在 A、B、C 里选哪个来做 X」。写不出这句话，说明题目还没定，回去问。
                    2. 评估维度先定，权重先定，再看方案。顺序反了，维度会被写成给结论找理由。
                    3. 每个候选方案至少读一手资料：代码、官方文档的对应版本、自己跑的只读命令。博客和转述只能当线索。
                    4. 能在仓库里量的就量：行数、调用次数、依赖数、提交频率。量出来的数字进证据日志，带命令和环境。
                    5. 查不到的事老实记「未覆盖」，不要用常识补。

                    ## 模板骨架
                    ```markdown
                    # 〈标题：要决定什么〉

                    ## 问题和决策点
                    一段话：背景（一两句）+ 要做的决策（一句）。后面列这次不决定什么。

                    ## 评估维度及权重
                    | 维度 | 权重 | 为什么重要（对我们） |
                    |---|---|---|
                    | 迁移成本 | 30% | 现有 12 个调用点要改 [E3] |

                    ## 候选方案
                    ### 方案 A：〈名字〉（版本）
                    它是什么、怎么工作（用一张图说，见规范）。适用条件、不适用条件。

                    ## 对比
                    | 维度 | 方案 A | 方案 B |
                    |---|---|---|
                    | 迁移成本 | 改 12 处，约 2 人日 [E3] | 无需改动 [E5] |
                    每一格都要有依据编号；没有依据的格子写「未验证」，不要留空，也不要写「较好」「一般」。

                    ## 验证
                    做了什么实验（命令）、结果是什么（数字 + 环境）、没做的实验是什么。

                    ## 结论和推荐
                    第一句话就是推荐。接着写：在什么前提下成立，前提变了怎么办。

                    ## 风险和未覆盖
                    每条风险写：会怎样发生、发生了影响什么、怎么提前发现。未覆盖的部分列清楚。
                    ```

                    ## 写作规则
                    - 结论先行：每节第一句是这节的结论，后面是依据。
                    - 对比表的每一格有证据编号 [E3]；数字带单位和口径。
                    - 推荐必须落在表里的数据上，不能出现表里没有的新理由。
                    - 画图、去 AI 味、证据与引用，分别遵循同名规范。

                    ## 好和坏
                    坏：「方案 B 性能更好，可扩展性强，社区活跃，是更优选择。」
                    好：「方案 B 在 `superagent-task` 的 1 万条任务记录上，列表查询从 420 ms 降到 85 ms（`EXPLAIN` 走了索引，E7，MySQL 8.0.36 本机）；社区活跃度没有量，不作为依据。」
                    """),
            pack(DESIGN, "写技术方案、设计文档、RFC 时使用：概述、背景现状、目标、方案调研和选型、整体架构、核心设计、验收方案、风险。", """
                    ---
                    genre: tech-design
                    research: investigate
                    needs_repo: true
                    word_range: [3000, 20000]
                    required_sections:
                      - [概述]
                      - [背景, 现状]
                      - [目标]
                      - [调研, 选型, 备选]
                      - [架构]
                      - [设计]
                      - [验收]
                      - [风险]
                    checks: [numbers, mermaid, concreteness, banned_phrases, links]
                    reviewers: [architect, verifier, implementer]
                    weights: 技术文章
                    max_open_questions: 5
                    standards: [技术画图规范（统一分层卡片风格）, 去 AI 味写作规范, 证据与引用规范]
                    ---
                    ## 这份文档是干什么的
                    你是负责这件事的人，写的是「我们打算怎么做」。读者是团队里的工程师和要拍板的人：工程师读完能开工，拍板的人读完能判断这条路对不对、什么时候能做完。

                    ## 研究这一步怎么做
                    先把情况摸清楚再动笔。这一步的产出是证据日志，是写作用的笔记，不放进文档：
                    1. 读要改的代码和相关的表、接口，弄清楚现在是怎么工作的，每处记一条证据。
                    2. 收集真实的问题和需求：出过的故障、用户和业务方提的要求、具体场景和数字。说明和资料里没有的，在提纲阶段问用户，不要自己编。
                    3. 找出至少两条别的路：业内常见做法、现成的组件、更简单的改法。
                    4. 设计里要用到的现有类、接口、表字段，逐个确认存在。

                    ## 文档结构
                    按下面的顺序写，标题用 1、2、2.1、2.1.1 这样编号。顺序本身就是思路：先让读者看到问题，再看到有哪几条路、为什么选这一条，最后才是这条路的细节。

                    ```markdown
                    # 〈要做的事〉技术方案

                    ## 1. 概述
                    两三段话：现在遇到了什么问题、影响了谁，所以要做什么、打算怎么做。读者只读这一节，也知道这件事的来龙去脉和结论。

                    ## 2. 背景现状
                    ### 2.1 当前问题
                    现在是怎么做的，哪里出了问题。真实出过的问题可以列成表（问题、现象、影响、是否解决），每类问题后面用几句话总结原因。
                    ### 2.2 需求和场景
                    谁要用、在什么场景下用、量有多大。每个场景写清楚业务在做什么、现在怎么凑合、为什么凑合不下去。
                    评审时一定会被问到的问题，用问答的形式提前答掉，例如「为什么不直接用 X？」。

                    ## 3. 目标
                    一两句话，写到能验收：做到什么程度，用什么衡量。

                    ## 4. 方案调研
                    ### 4.1 方案一：〈名字〉
                    做法是什么，用一段话说清楚，需要时配一张小图。推荐的方案在标题后标【推荐】。
                    ### 4.2 方案二……（至少三个，其中可以包括「保持现状或小改」）
                    ### 4.x 方案对比和选型结论
                    先用一张表把各方案放在一起比：

                    | 方案 | 优点 | 缺点 |
                    |---|---|---|
                    | 方案一：〈名字〉 | 一两句完整的话 | 一两句完整的话 |
                    | 方案四：〈名字〉【推荐】 | …… | …… |

                    表格放不下、需要展开解释的优缺点，在表格后面用段落补。最后一段写选型结论：从哪几个角度比较、为什么选这个。

                    ## 5. 整体架构
                    推荐方案由哪些部分组成、各管什么，配一张总览图（画法见《技术画图规范（统一分层卡片风格）》），图后用几句话按图的顺序讲一遍。

                    ## 6. 核心设计
                    按功能分小节，每节先用一段话说清思路，再给能动手的东西：流程步骤、接口定义、数据结构、存储设计、关键伪代码。复杂的流程配时序图或状态图。

                    ## 7. 验收方案
                    做完了怎么判断做对了。用表格：验收项、怎么验、通过标准。功能、性能、异常恢复各有至少一项；性能要写清楚看哪几个指标、在什么环境下测、达到多少算通过。

                    ## 8. 风险
                    可能影响结果的事，以及打算怎么应对。

                    ## 9. 后续规划
                    这次之后还打算做什么。没有就不写这一节。
                    ```

                    ## 怎么写
                    - 站在自己的位置写：「我们需要」「建议」「会先做」。不写评价这份文档本身的话，比如「本方案补上了四样东西」「这份文档将介绍」。
                    - 用跟同事说话的口气。「加节点就得再申请一个消费组，扩容流程很麻烦」比「扩容链路存在较高的流程成本」好。不用比喻和修辞，比如「只有一道闸」「钱全部白花」。
                    - 问题和需求用真实的事撑住：哪个业务、什么现象、多大的量。没有真实数据的，写清楚「待补：需要 XX 的数据」，不编。
                    - 能并排比较的内容用表格：方案的优缺点、问题清单、字段、接口、验收项。步骤用编号列表，每一条是完整的一句话。前因后果、取舍理由写成段落。
                    - 正文不写文件路径、行号和证据编号。设计部分给接口、数据结构、伪代码这类新东西；提到现有代码时，说模块和类名就够了，一节里一般不超过两三个。
                    - 方案调研要公平：每个方案写出真实的优点，包括技术上更好但因为其他原因没选的。
                    - 「提升性能」「增强可扩展性」这类话要带数字或比较对象，否则删掉。
                    - 画图、去 AI 味、证据与引用，分别遵循同名规范。

                    ## 好和坏
                    坏（评价文档本身）：「这个方案给成本控制补上四样东西：预算、便宜的判断……」
                    好（站在自己的位置）：「我们打算在成本模块里加上按美元计的预算，并把判断任务难度的开销降下来。」

                    坏（修辞）：「现在对花费只有一道闸。」
                    好（日常说法）：「现在只能按公司限制每个月的 token 总量。」

                    坏（像审计记录）：「`TaskModelRouter.choose` 让判断模型从最贵的开始试（`TaskModelRouter.java:70-96`，[E4]）。」
                    好（像同事写的）：「每个任务开工前，系统先让一个模型判断难度。做判断的模型是从最贵的开始试的，所以一个十秒钟能做完的小任务，也要先付一次最贵模型的钱。」

                    坏（空洞的要点）：「- 扩展性差 - 运维复杂 - 成本高」
                    好（表格里每格一句完整的话）：「| 多消费组订阅 | 用 Kafka 现有能力，不用开发 | 加节点就得再申请一个消费组，扩容要走一遍审批 |」
                    """),
            pack(WECHAT, "写公众号文章、对外稿件时使用：读者视角、开头抓人、结尾落点、短句短段。", """
                    ---
                    genre: wechat
                    research: collect
                    needs_repo: false
                    word_range: [1500, 8000]
                    required_sections:
                      - [结尾, 小结, 总结, 行动]
                    checks: [links, numbers, wechat, banned_phrases]
                    reviewers: [editor, fact_checker, reader]
                    weights: 公众号
                    standards: [去 AI 味写作规范]
                    ---
                    ## 目标
                    写出读者愿意读完、读完知道该做什么的文章。

                    ## 结构
                    1. 标题：说清读者能得到什么，不超过 30 字。
                    2. 开头：前三句讲一个具体场景或一个反常的数字，不写「随着……的发展」。
                    3. 正文：每节一个论点，节首句就是论点；论点后面跟例子、数据或引用。
                    4. 结尾：给一个读者今天就能做的动作，不写展望。

                    ## 写作规则
                    - 一段不超过 150 字，一句不超过 40 字。
                    - 用具体的人、事、数字，不用形容词堆叠。
                    - 引用的数据和观点都要有来源（资料编号 [S1] 或链接）。
                    - 技术名词第一次出现时用一句话解释。

                    ## 好和坏
                    坏：「写提纲是提升写作效率的关键环节，值得每一位写作者重视。」
                    好：「访谈的 12 个团队里，先写提纲的 9 个团队，初稿返工次数是另外 3 个团队的一半。」
                    """),
            pack(GENERAL, "没有更合适的文体时使用：报告、讲义、说明文等长文的通用写法。", """
                    ---
                    genre: general
                    research: collect
                    needs_repo: false
                    word_range: [500, 30000]
                    required_sections:
                      - [结论, 小结, 总结, 下一步]
                    checks: [links, numbers]
                    reviewers: [editor, fact_checker, reader]
                    weights: 报告
                    standards: [去 AI 味写作规范]
                    ---
                    ## 目标
                    读者读完知道你的结论，并能据此行动。

                    ## 结构
                    - 开头一段给出结论和读者要做的事。
                    - 正文按读者关心的顺序展开，每节一个论点，节首句是结论。
                    - 资料里的事实和数字标注来源 [S1]；自己的推断明确写成推断。
                    - 结尾列出没解决的问题和下一步。

                    ## 写作规则
                    - 删掉任意一段文章是否变差？不变差就删掉。
                    - 每节至少有一个可以核对的具体内容：数字、名字、出处。
                    - 不确定的写「不确定」，不要用语气词掩饰。
                    """),
            // Its text and sample picture live in resources/skills/builtin: Markdown with shell and HTML in it reads badly in a text block.
            pack(DIAGRAMS, "文档里画任何技术图时使用：架构总览、模块分层、流程、时序、数据模型、状态图，全部用同一套 HTML/SVG 分层卡片风格画，再用无头 Chrome 渲染成 PNG 图片交付，不用 Mermaid。附样例图、真实色值、源码骨架、渲染命令、各类图的画法和自查项。", resource("diagrams.md")),
            pack(PLAIN, "写任何要给人认真读的文档时使用：禁用词和句式、结论先行、一段一事、每节有可核对的具体内容。", """
                    ## 总则
                    读者能看出一段话是「写出来凑篇幅的」还是「有东西要说的」。去 AI 味就是两件事：删掉凑篇幅的话，补上可核对的东西。

                    ## 结论先行
                    - 每节第一句是这节的结论；全文第一段是全文的结论。
                    - 一段只讲一件事。一段里出现「另外」「此外」引出新话题，就拆段。
                    - 结尾不写总结段重复前文。没话说就在最后一个有内容的段落结束。

                    ## 站在自己的位置，用日常的话
                    - 作者就是做这件事的人：写「我们需要」「建议」「会先做」，不写评价文档自己的话（「本方案补上了……」「本文将介绍……」）。
                    - 用跟同事说话的口气，不用比喻和修辞（「只有一道闸」「钱全部白花」「打出组合拳」）。一个说法要是开会时不会这么讲，就换掉。

                    ## 段落和列表各有用处
                    前因后果、取舍理由写成段落，句子之间用「因为」「所以」「但」连起来。
                    问题清单、步骤、优缺点可以分条，但每一条是一句完整的话，不是几个词的堆砌（「扩展性差」不算一条，「加节点就得再申请一个消费组」才算）。

                    ## 不写「不做什么」
                    不写「非目标」「本文不讨论」「这次不处理」这类声明。要做的事写清楚了，范围就清楚了。
                    确实有人会误以为包含在内的事，在相关段落里顺带说一句为什么不在这次。

                    ## 代码名少而准
                    给人读的文档里，类名、函数名、路径越多越难读。能用一句话说清的就用话说；读者要据此动手的才写名字，一节里一般不超过两三个。

                    ## 每节有可核对的具体内容
                    每一节至少有一项读者能自己去核对的东西：数字、配置值、版本号、具体的名字（模块、功能、表）。
                    没有的那一节，要么补，要么删。

                    ## 禁用词和句式
                    | 不要写 | 为什么 | 改成 |
                    |---|---|---|
                    | 值得注意的是、需要指出的是 | 直接写那件事就行 | 删掉前缀 |
                    | 不仅……更是…… / 不仅仅是…… | 套路对仗，通常没有信息 | 只写更重要的那半句 |
                    | 赋能、抓手、闭环、打通、全方位、多维度、助力 | 空词 | 说具体做了什么 |
                    | 提升性能、增强可扩展性、优化体验（不带数字） | 无法核对 | 「P95 从 420 ms 到 85 ms」 |
                    | 总而言之、综上所述、总的来说 + 重复前文 | 凑篇幅 | 删整段 |
                    | 随着……的发展、在当今…… | 无信息开头 | 直接写事实 |
                    | 众所周知、不难发现、毋庸置疑 | 替读者下判断 | 给依据 |

                    ## 好和坏
                    坏：「值得注意的是，缓存不仅仅是性能优化手段，更是系统可扩展性的重要保障，全方位赋能业务发展。」
                    好：「`SkillService.list` 加 60 秒缓存后，同一请求第二次返回从 18 ms 降到 1 ms（E4）。代价：管理员改了 skill 最多 60 秒后才生效。」

                    坏：「综上所述，本方案具有重要意义。」（整段删）
                    好：最后一节写「待定问题」，列三条还没定的事。

                    ## 写完自查
                    - 每节首句是结论吗？
                    - 每节有数字、路径、标识符、版本或命令吗？
                    - 禁用词表里的词还剩几个？
                    - 把形容词都删掉，意思还在吗？在，就别要这些形容词。
                    """ + LEXICON),
            pack(EVIDENCE, "写调研、方案、评审等要让人信服的文档时使用：证据日志的格式、代码引用写法、数字怎么写、链接怎么写。", """
                    ## 总则
                    文档里每个关键判断都能追到一条证据。证据写在证据日志里，编号 E1、E2……；证据日志是研究时的笔记，平台用它核对数字和命令。
                    正文里写不写证据编号，由文体包定：技术方案不写，像文章一样直接写事实；技术调研的对比结论要让人逐条追溯，写成 [E3]。
                    没有证据的判断，写成「未验证」或者删掉。

                    ## 证据日志格式
                    每条证据以 `### E编号 | 类型 | 要点` 开头，类型四选一：

                    ````markdown
                    ### E1 | 代码 | superagent-task/src/main/java/com/superagent/task/TaskService.java:827-833
                    看到什么：resolveKind 在 kind 为空时按 repo 是否存在选 coding 或 general。

                    ### E2 | 命令 | grep -rn "TenantContext.require" superagent-task/src/main | wc -l
                    输出：
                    ```
                    14
                    ```
                    说明：task 模块里有 14 处按公司过滤。

                    ### E3 | 数字 | 列表查询 420 ms
                    环境：MySQL 8.0.36，本机，1 万条记录，第 3 次运行的中位数
                    来源：E2

                    ### E4 | 文档 | Mermaid 官方文档 | 版本 11.17.0 | https://mermaid.js.org/syntax/flowchart.html
                    摘录：节点文字含括号时要加引号。
                    ````

                    ## 代码引用
                    - 证据日志里：写 `path:行号` 或 `path:起-止`，路径从仓库根算起；要指到具体符号时写 `path:行号#符号`，符号必须出现在那几行里。行号要核对过。
                    - 正文里：不写路径和行号。要让读者找到代码时，说模块和类名就够了（「任务选模型的逻辑在 superagent-cost 的 TaskModelRouter 里」）。

                    ## 数字
                    - 每个数字写：数值、单位、口径、环境（版本、机器、数据量）、取了第几次。
                    - 数字必须出现在证据日志里，正文里的数字要能在日志里找到。
                    - 估算写成估算：「约 2 人日（按改 12 处、每处 1 小时估）」。

                    ## 命令
                    - 只用只读命令：`cat`、`grep`、`rg`、`ls`、`wc`、`git log`、`git show`、`git diff` 等；不改文件、不联网、不跑构建。
                    - 命令在仓库根目录执行；输出太长只贴相关的几行，并写明截取了哪里。

                    ## 链接
                    链接要写版本或日期：「Spring Boot 3.5 参考文档（2025-06 访问）」，不要只贴首页。

                    ## 好和坏
                    坏：「根据调研，该方案性能较好。」
                    好（技术调研）：「该方案在 1 万条记录上列表查询 85 ms（E3，MySQL 8.0.36，本机，第 3 次中位数）。」
                    好（技术方案）：「在本机 1 万条任务记录上，加索引后列表查询从 420 毫秒降到 85 毫秒。」
                    """));

    /** Pictures a built-in skill's text refers to as {@code images/<name>}, by skill name: copied in when it's seeded. */
    public static final java.util.Map<String, java.util.List<String>> IMAGES = java.util.Map.of(
            DIAGRAMS, java.util.List.of("layered-architecture-example.png"));

    static byte[] image(String name) {
        try (java.io.InputStream in = GenreSeeds.class.getResourceAsStream("/skills/builtin/" + name)) {
            if (in == null) {
                throw new IllegalStateException("missing built-in skill resource " + name);
            }
            return in.readAllBytes();
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static String resource(String name) {
        return new String(image(name), java.nio.charset.StandardCharsets.UTF_8);
    }

    /** A text resource on the classpath, by absolute path. */
    static String text(String path) {
        try (java.io.InputStream in = GenreSeeds.class.getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException("missing built-in resource " + path);
            }
            return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static SkillRequest pack(String name, String description, String content) {
        return new SkillRequest(name, description, "写作", content, true, "company");
    }

    private GenreSeeds() {
    }
}
