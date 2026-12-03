package com.admin;

import com.admin.common.aop.LogRedact;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Slf4j
@SpringBootApplication
@EnableAsync
@EnableScheduling
public class AdminApplication {

    public static void main(String[] args) {
        SpringApplication.run(AdminApplication.class, args);
    }

    /**
     * 提供独立的多线程定时任务调度池，消除启动期 "No TaskScheduler/ScheduledExecutorService bean found" 告警，
     * 防止告警推送/节点同步等耗时操作阻塞每 20 秒指标刷盘与每分钟到期巡检任务。
     */
    @Bean
    public TaskScheduler taskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(4);
        scheduler.setThreadNamePrefix("tms-sched-");
        scheduler.setRemoveOnCancelPolicy(true);
        scheduler.setWaitForTasksToCompleteOnShutdown(false);
        scheduler.setErrorHandler(t -> log.error("定时任务执行未捕获异常: {}",
                LogRedact.redact(t.getMessage()), LogRedact.safe(t)));
        return scheduler;
    }

}
