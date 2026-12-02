package com.superagent.web.plugin;

import com.superagent.api.ApiResponse;
import com.superagent.api.plugin.PluginDto;
import com.superagent.plugin.api.TaskKindPlugin;
import com.superagent.task.PluginSettings;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** The kinds of task the installed plugins bring: their page scripts for everyone, their settings for admins. */
@RestController
public class PluginController {

    private final List<TaskKindPlugin> plugins;
    private final PluginSettings settings;

    public PluginController(List<TaskKindPlugin> plugins, PluginSettings settings) {
        this.plugins = plugins;
        this.settings = settings;
    }

    @GetMapping("/api/v1/plugins")
    public ApiResponse<List<PluginDto>> list() {
        return ApiResponse.ok(plugins.stream().filter(p -> !p.description().isBlank())
                .map(p -> new PluginDto(p.kind(), p.label(), p.script(), List.of(), splits(p))).toList());
    }

    @GetMapping("/api/v1/admin/plugins/settings")
    public ApiResponse<List<PluginDto>> settings() {
        return ApiResponse.ok(settings.plugins().stream().map(this::withSettings).toList());
    }

    @PutMapping("/api/v1/admin/plugins/{kind}/settings")
    public ApiResponse<PluginDto> save(@PathVariable String kind, @RequestBody Map<String, String> values) {
        settings.save(kind, values);
        return ApiResponse.ok(settings.plugins().stream().filter(p -> p.kind().equals(kind)).findFirst().map(this::withSettings)
                .orElseThrow());
    }

    private static boolean splits(TaskKindPlugin p) {
        return p instanceof com.superagent.plugin.api.SubtaskKind;
    }

    private PluginDto withSettings(TaskKindPlugin p) {
        Map<String, String> values = settings.values(p.kind());
        return new PluginDto(p.kind(), p.label(), p.script(), p.settings().stream()
                .map(s -> new PluginDto.Setting(s.key(), s.label(), s.help(), s.type().name().toLowerCase(), s.defaultValue(),
                        s.min(), s.max(), values.get(s.key()))).toList(), splits(p));
    }
}
