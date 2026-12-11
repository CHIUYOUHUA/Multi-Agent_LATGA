package micro.common;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * 埋入錯誤用的開關，只能在啟動時指定（--faults=M01,M02），沒有任何 API 可以開關。
 * 目前沒有埋任何錯誤（等討論後再埋，候選清單在 docs/微服務錯誤候選清單.md），開關先保留。
 */
@Component
public class Faults {

    private static final Logger LOG = LoggerFactory.getLogger(Faults.class);

    private final Set<String> enabled;

    public Faults(@Value("${faults:}") String faults, @Value("${micro.service}") String service) {
        this.enabled = Arrays.stream(faults.split(","))
                .map(String::trim).filter(s -> !s.isEmpty()).map(String::toUpperCase)
                .collect(Collectors.toCollection(TreeSet::new));
        LOG.info("[{}] 埋入的錯誤：{}", service, enabled.isEmpty() ? "全部關閉（正確版本）" : enabled);
    }

    public boolean on(String id) {
        return enabled.contains(id);
    }
}
