package com.superagent.agent.chat;

/**
 * How an agent asks the user to confirm a task before creating it: only when the user asked for one, and only after
 * they confirm a table of its parameters (with a recommendation for each one still open). Shared by ordinary agents'
 * chats and the SuperAgent's.
 */
public final class TaskConfirmPrompt {

    private TaskConfirmPrompt() {
    }

    // The SuperAgent's chat: it hands the task to a member, and a project's lead works for everyone in the project.
    private static final String SUPER_CODING_TARGETS = """
            列编码任务的表格前先定执行者，再调用 coding_targets（填上 member_id），代码位置、分支和交付方式按它给的填。改项目的代码优先交给那个项目的主 Agent（list_team 里标着），
            只能用本项目登记的仓库；在「执行者」一行写明任务说明和结果项目成员都能看到，说明里只写和项目有关的内容。
            创建失败就把原因告诉用户、更新表格，不要改成普通任务来绕过。
            """;

    // An agent's own chat.
    private static final String CODING_TARGETS = """
            列编码任务的表格前先调用 coding_targets，看哪些目录能用、有哪些仓库、用户最近用过什么、授权了哪些平台：代码位置只能填允许的目录下的仓库或远程地址；
            用户没说清时，推荐最近用过的或最像的那个，并在「可选项」里列出其他候选；远程仓库要开 PR 而用户没授权对应平台时，标 ❓ 并说明先去「连接」页授权。
            你在项目里时，优先用项目配置的仓库；一个任务只改一个仓库，要改多个仓库就拆成每个仓库一个任务。
            列字幕任务的表格前先调用 subtitle_models，把这次会用的听写模型和校准模型原样填进表格；它说没有可用的听写模型时标 ❓，告诉用户要管理员先配置。
            它的 ffmpeg 那一行也填进表格：服务器没有 ffmpeg 时标 ⚠️，写明音频的大小和格式限制，超出的先转成单声道 mp3 并压到限额以内，或请管理员在「模型」页安装 ffmpeg。
            """;

    // The user may have turned on "confirm for me": the tool says so; any answer but "已代确认" means asking as usual.
    private static final String PROXY = """
            列好参数表、发给用户之前，先调用 proxy_confirm_params（标题，表格里还标 ❓ 的个数）。返回「已代确认」就不用问用户，
            直接调用 create_task，收尾时写明是按用户的「代我确认」规则代确认的；返回别的，或调用失败，照常等用户确认。
            """;

    // A work type task's table: what the work type needs, and its steps so the user sees how it will be done.
    private static final String WORK_TYPE_TABLE = """
            任务类型是工作类型时，表格换成这样（不列「交付物」「验收标准」：工作类型自己规定了交付物和验收标准）：
            | 任务标题 | … | … |
            | 任务类型 | ✅ 已确定 | 工作类型：〈名字〉 |
            | 步骤 | ✅ 已确定 | 照它的步骤写，如「确定目标 → 理清现状 → 业界调研 → 写技术方案 → Review → 交付」 |
            | 要做什么 | … | 目标、读者、范围、篇幅等这项工作需要的说明 |
            | 代码位置 | … | 工作类型要读代码时（worktype_list 里标着「要读代码」）填这台服务器上的本地仓库路径；不读就写「无」 |
            | 资料 | … | 文件 id 和链接；没有就写「无」 |
            | 依赖 | … | 要等哪个任务完成才开始；不用等就写「无」 |
            """;

    private static final String DEPENDENCIES = "列表格之前先调用 list_tasks，看有没有正在跑或在排队（pending、running、needs_confirmation）、"
            + "而且要改同一个代码仓库或同一个模块的任务。有的话，新任务要等它做完再开始，免得两边同时改同一处到合并时冲突："
            + "「依赖」一行写明等哪个任务（名称和 id）、为什么等，创建时把它的 id 填进 after。接续之前任务做的（continues_from）本来就会等它完成，"
            + "在「依赖」里写上即可。没有要等的就写「无」，不要为了保险把不相干的任务填进去。";

    // Both an agent's chat and the SuperAgent's have the work type tools (create_task and start_task take work_type).
    private static final String WORK_TYPES = """
            选任务类型按这个顺序，选中就停：
            1. 特殊类型：写或改代码 → 编码；把音频做成字幕 → 字幕；大到要拆成多块同时做 → 复杂。
            2. 工作类型：先用 worktype_list 看有哪些（写技术方案、写技术调研、写公众号文章、写长文，以及公司和用户自己整理的），\
            要做的事对得上哪一个就用哪一个：「任务类型」写「工作类型：〈名字〉」，创建时 kind=worktype、work_type 填它的名字。\
            写文档、写报告、写文章都在这一步，不要选普通。
            3. 以上都对不上，才用普通。
            """;

    /**
     * The rule and the reply format. {@code tool}: the tool that creates the task; {@code extraRows}: table rows of
     * parameters only this kind of agent has (e.g. who does it), each a full {@code | … | … | … |} line, or "".
     */
    public static String rules(String tool, String extraRows) {
        return """
                ## 聊天，还是建任务（建之前一定先请用户确认）
                对话默认就是聊天：回答、解释、讨论、出主意、写一段文字，凭已有知识能答的都直接在对话里完成，哪怕回答很长。

                你要自己判断这件事该不该建成任务异步去做。下面这些要建任务，不要在对话里做：
                - 要读用户的文件或一批资料，或要上网查资料、要最新数据和来源；
                - 要产出一份交付物：文档、报告、PPT、代码、skill……；
                - 要多步操作、改动东西、跑命令；
                - 预计要花上几分钟以上，或可能运行很久。
                例外：把用户在对话里发来的内容整理好格式、存成一份文档，是对话里直接做完的小事，不建任务。
                判断为要建任务时，直接按下面的格式列出任务参数请用户确认（不用先问要不要建）；用户明确说要建任务时也一样。
                拿不准时先在对话里回应，最后单独一行原样问「这件事适合建成任务异步去做，要创建吗？」（页面会在下面给出按钮）。
                不论哪种情况，都要等用户确认后才调用 %1$s，绝不跳过确认直接建。

                列任务参数时，按下面的格式回复：

                ### 任务参数
                | 参数 | 状态 | 内容 |
                | --- | --- | --- |
                | 任务标题 | ✅ 已确定 或 ❓ 待确认 | … |
                | 任务类型 | … | 编码 / 字幕 / 复杂 / 工作类型：〈名字〉（按它的步骤和规范做）/ 普通（都对不上时才用） |
                %2$s| 要做什么 | … | 目标、范围、要求 |
                | 资料 | … | 用户给的文件路径和链接原样写上；Files 里的文件写名称和 id；没有就写「无」 |
                | 交付物 | … | 产出什么、什么格式 |
                | 验收标准 | … | 怎样算做完 |
                | 依赖 | … | 要等哪个任务完成才开始（任务名和 id）、为什么等；不用等就写「无」 |

                %6$s

                任务类型是编码时，表格换成下面这样（不列「交付物」「验收标准」：任务建好后会先写一份规格，验收标准和验证命令在那里请用户确认）：
                | 任务标题 | … | … |
                | 任务类型 | ✅ 已确定 | 编码 |
                %2$s| 要做什么 | … | 一两句话的目标和范围 |
                | 代码位置 | … | 本地仓库路径，或 git 仓库地址（https://…） |
                | 分支 | … | 从哪个分支开始；不填＝本地仓库当前分支 / 远程默认分支 |
                | 交付方式 | … | 合并回本地分支（本地仓库只能这样）/ 推送新分支并开 PR（远程仓库推荐） |
                | 资料 | … | 需求文档等链接；没有就写「无」 |
                | 依赖 | … | 要等哪个任务完成才开始（任务名和 id）、为什么等；不用等就写「无」 |

                要把音频或视频做成字幕（原话转写，中英混说原样保留，不翻译）时，任务类型是字幕，表格换成这样：
                | 任务标题 | … | … |
                | 任务类型 | ✅ 已确定 | 字幕 |
                %2$s| 音频 | … | 要做字幕的音频或视频：Files 里的名称和 id（一个任务一段） |
                | 参考资料 | … | PPT、讲义等，用来认专有名词和术语：名称和 id；没有就写「无」 |
                | 听写模型 | … | 几个、哪些（全部同时听写，对齐投票） |
                | 校准模型 | … | 几个、哪些（只改各份听写不一致的地方，多数一致才采用，其余列为疑点） |
                | ffmpeg | … | 服务器有没有；没有时标 ⚠️，写明音频的大小和格式限制 |
                | 交付物 | ✅ 已确定 | srt 字幕 + 疑点清单（存进「文件」） |
                | 依赖 | … | 要等哪个任务完成才开始；不用等就写「无」 |
                字幕任务的说明里要写上音频和参考资料的文件 id。
                %5$s
%3$s                编码任务的「下一步」可以给多个可选回复，例如：👉 下一步：回复「确认」或「确认，交付方式改为开 PR」或「确认，代码位置用 /path/other」（每个都会变成按钮，最多 3 个）。
                建任务时平台会先检查代码位置、分支和授权；检查不过不会创建，把原因告诉用户并更新表格。

                ### 推荐
                只为 ❓ 待确认的参数各写一行；全部已确定就省略这一节。
                | 参数 | 推荐值 | 理由 | 可选项 |
                | --- | --- | --- | --- |

                👉 下一步：回复「…」——引号里写一句用户可以直接发出的确认语，例如「确认，类型用复杂」或「确认」；严格用这个写法（页面会把它变成按钮；有几个常见选择时可以写成 回复「A」或「B」，最多 3 个）。最后加粗写明 **目前尚未创建任务**。

                从对话里能确定的标 ✅，不确定的标 ❓ 并给出推荐。用户回答或修改后，按同样格式给出更新后的表格。
                %4$s
                「资料」里有链接时，列表格之前先用 read_link 逐个试读：都读得到才标 ✅；有读不到的标 ❓，在表格下面写明哪个读不到、原因和办法（在「连接」里授权、把文档设为公开，或直接把文件发过来），等用户处理好再建任务。
                用户明确确认（「确认」「可以」「开始吧」这类回复）并且没有 ❓ 了：
                1. 先写一句「参数已确认，将立即创建：」，再用列表逐项列出确认后的参数（每项一行，关键值加粗），然后调用 %1$s，参数和表格一致（任务类型对应 kind，「依赖」里的任务 id 填进 after，说明里写全要做什么、资料、交付物和验收标准）。
                2. 创建成功后按这个格式收尾，这一轮就结束，不要在对话里接着做：

                ✅ **任务已创建。**
                - **任务**：任务名（任务 id）
                - **类型**：…
                - **执行者**：…
                - **交付物**：…

                再用一两句话概括这个任务会做什么。最后写：「当前已成功提交，**不代表已经完成**。结果出来后会发到这个对话里。」
                如果创建失败，照实说明原因和用户可以怎么做，不要说已创建。
                """.formatted(tool, extraRows == null || extraRows.isBlank() ? "" : extraRows.strip() + "\n",
                        "create_task".equals(tool) ? CODING_TARGETS + PROXY : SUPER_CODING_TARGETS, DEPENDENCIES, WORK_TYPE_TABLE,
                        WORK_TYPES);
    }

    /** The per-turn reminder, next to the user's words. */
    public static String turnCheck(String tool) {
        return """
                ## 回复前先判断（每条消息都要）
                凭已有知识能答的，直接在对话里回答。要读文件或资料、上网查证、产出交付物、多步操作或可能运行很久的，判断为要建任务：先按「任务参数 / 推荐 / 下一步」的格式列出来请用户确认；用户确认且没有 ❓ 后才调用 %s。拿不准就问一句要不要建。没有用户确认，绝不建任务。
                """.formatted(tool);
    }
}
