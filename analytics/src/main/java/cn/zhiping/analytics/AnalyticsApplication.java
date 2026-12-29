package cn.zhiping.analytics;

import cn.zhiping.discovery.NacosRegistration;
import cn.zhiping.discovery.RequestLogFilter;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
@EnableScheduling
@Import({NacosRegistration.class, RequestLogFilter.class})
public class AnalyticsApplication {
    public static void main(String[] args) {
        SpringApplication.run(AnalyticsApplication.class, args);
    }
}
