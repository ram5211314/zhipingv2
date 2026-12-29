package cn.zhiping.applications;

import cn.zhiping.discovery.NacosRegistration;
import cn.zhiping.discovery.RequestLogFilter;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
@Import({NacosRegistration.class, RequestLogFilter.class})
public class ApplicationsApplication {
    public static void main(String[] args) {
        SpringApplication.run(ApplicationsApplication.class, args);
    }
}
