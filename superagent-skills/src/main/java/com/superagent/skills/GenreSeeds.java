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

    public static final String DIAGRAMS = "技术画图规范（统一分层卡片风格）", PLAIN = "去 AI 味写作规范", EVIDENCE = "证据与引用规范";

    /** The ones the platform looks up by name: built in, so they can't be deleted or renamed (see SkillService). */
    public static final java.util.Set<String> BUILT_IN = java.util.Set.of(DIAGRAMS, PLAIN, EVIDENCE);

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
