package Karate.agent;

import Karate.tools.SwaggerSpec;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;

/** 偵錯 Agent 要分辨 Swagger 錯還是 API 錯時，讀端點的規定。Swagger 可能很大，不放進 prompt。 */
final class EndpointSpecTool {

    private final SwaggerSpec spec;

    EndpointSpecTool(SwaggerSpec spec) {
        this.spec = spec;
    }

    @Tool("讀一個端點在 Swagger 的規定（參數的位置、必填、型別、範圍、長度、enum、pattern）。")
    public String getEndpointSpec(@P("端點，例如 POST /things") String endpointKey) {
        SwaggerSpec.Endpoint ep = spec.endpoint(endpointKey == null ? "" : endpointKey.trim());
        return ep == null ? "ERROR: Swagger 沒有 " + endpointKey + "，可用的端點：" + spec.endpointKeys() : ParamTools.specJson(ep);
    }
}
