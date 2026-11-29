package com.relay.admin;

import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.dataformat.yaml.YAMLMapper;
import tools.jackson.dataformat.yaml.YAMLWriteFeature;

/** 读写由管理页面维护的 YAML 文件：键名用 kebab-case，和手写的 server.yml / agent.yml 风格一致。 */
public final class ConfigYaml {

    public static final YAMLMapper YAML = YAMLMapper.builder()
            .propertyNamingStrategy(PropertyNamingStrategies.KEBAB_CASE)
            .disable(YAMLWriteFeature.WRITE_DOC_START_MARKER)
            .enable(YAMLWriteFeature.MINIMIZE_QUOTES)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .changeDefaultPropertyInclusion(incl -> incl.withValueInclusion(JsonInclude.Include.NON_NULL))
            .build();

    private ConfigYaml() {
    }

    /** 文件开头的说明注释（英文）。 */
    public static String header(String what, String precedence) {
        return "# " + what + "\n"
                + "# Maintained by the relay admin UI: every save rewrites this whole file (hand-written comments are not kept).\n"
                + "# Previous versions can be viewed and restored in the UI (Change history).\n"
                + "# " + precedence + "\n";
    }
}
