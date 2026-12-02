package com.superagent.plugin.writing;

import com.superagent.plugin.api.CheckInput;
import com.superagent.plugin.api.CheckProvider;
import com.superagent.plugin.api.HarnessState;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/** The checks on a written document a work type's writing step can name: numbers, links, banned phrases, code references… */
@Component
public class WritingChecks implements CheckProvider {

    private static final Map<String, String> CHECKS = new LinkedHashMap<>();

    static {
        CHECKS.put(GenrePack.CODE_REFS, "正文里写的 path:行号 在仓库里真的存在");
        CHECKS.put(GenrePack.EVIDENCE_IDS, "引用的证据编号都在证据日志里（要有记证据的步骤）");
        CHECKS.put(GenrePack.NUMBERS, "正文里的数字在笔记或证据里有出处");
        CHECKS.put(GenrePack.MERMAID, "Mermaid 图的语法正确");
        CHECKS.put(GenrePack.CONCRETENESS, "每节都有可核对的具体内容（数字、名字、出处）");
        CHECKS.put(GenrePack.BANNED, "没有成片的套话和禁用词（零星一个只提醒）");
        CHECKS.put(GenrePack.LINKS, "链接都能打开");
        CHECKS.put(GenrePack.WECHAT, "公众号排版：标题长度、段落长度、配图");
    }

    private Function<String, ArticleChecks.LinkStatus> linkProbe = new LinkProbe();

    /** Tests: links answered without the network. */
    void setLinkProbe(Function<String, ArticleChecks.LinkStatus> probe) {
        this.linkProbe = probe;
    }

    @Override
    public Map<String, String> checks() {
        return CHECKS;
    }

    @Override
    public List<HarnessState.PlatformCheck> run(Set<String> names, CheckInput in) {
        GenrePack pack = new GenrePack(in.workType(), in.workType(), in.investigates() ? GenrePack.INVESTIGATE : GenrePack.COLLECT,
                in.repoRequired(), 0, Integer.MAX_VALUE, in.sections(), List.copyOf(names), List.of(), null, 5, 0,
                in.standards(), List.of());
        ArticleChecks.Result r = ArticleChecks.run(new ArticleChecks.Input(null, List.of(), in.document(), Map.of(), in.notes(),
                in.fileExists(), linkProbe, new ArticleChecks.Tech(pack, in.evidence(), in.repoRoot()), in.lexicon()));
        List<HarnessState.PlatformCheck> out = new ArrayList<>();
        r.items().forEach(i -> out.add(new HarnessState.PlatformCheck(i.check(), !i.failed(),
                (i.where() == null ? "" : i.where() + "：") + i.note(), "WARN".equalsIgnoreCase(i.level()))));
        return out;
    }
}
