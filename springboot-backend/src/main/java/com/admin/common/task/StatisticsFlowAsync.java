package com.admin.common.task;


import com.admin.entity.StatisticsFlow;
import com.admin.entity.User;
import com.admin.service.StatisticsFlowService;
import com.admin.service.UserService;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

@Slf4j
@Configuration
@EnableScheduling
public class StatisticsFlowAsync {

    @Resource
    UserService userService;

    @Resource
    StatisticsFlowService statisticsFlowService;

    private final AtomicBoolean running = new AtomicBoolean(false);

    @Scheduled(cron = "0 0 * * * ?")
    public void statistics_flow() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        try {
            LocalDateTime currentHour = LocalDateTime.now().withMinute(0).withSecond(0).withNano(0);
            String hourString = currentHour.format(DateTimeFormatter.ofPattern("HH:mm"));
            long time = new Date().getTime();

            // 删除48小时前的数据
            long cutoffMs = time - 48L * 60 * 60 * 1000;
            statisticsFlowService.remove(
                    new LambdaQueryWrapper<StatisticsFlow>()
                            .lt(StatisticsFlow::getCreatedTime, cutoffMs)
            );

            List<User> list = userService.list();
            if (list == null || list.isEmpty()) {
                return;
            }
            List<StatisticsFlow> statisticsFlowList = new ArrayList<>(list.size());

            for (User user : list) {
                if (user == null || user.getId() == null) {
                    continue;
                }
                try {
                    long inFlow = user.getInFlow() == null ? 0L : user.getInFlow();
                    long outFlow = user.getOutFlow() == null ? 0L : user.getOutFlow();
                    long currentTotalFlow = Math.max(0L, inFlow + outFlow);

                    // 从数据库获取上一次记录
                    StatisticsFlow lastFlowRecord = statisticsFlowService.getOne(
                            new LambdaQueryWrapper<StatisticsFlow>()
                                    .eq(StatisticsFlow::getUserId, user.getId())
                                    .orderByDesc(StatisticsFlow::getId)
                                    .last("LIMIT 1")
                    );

                    long incrementFlow = currentTotalFlow;
                    if (lastFlowRecord != null && lastFlowRecord.getTotalFlow() != null) {
                        long lastTotalFlow = lastFlowRecord.getTotalFlow();
                        incrementFlow = currentTotalFlow - lastTotalFlow;
                        if (incrementFlow < 0) {
                            incrementFlow = currentTotalFlow;
                        }
                    }

                    StatisticsFlow statisticsFlow = new StatisticsFlow();
                    statisticsFlow.setUserId(user.getId());
                    statisticsFlow.setFlow(incrementFlow);
                    statisticsFlow.setTotalFlow(currentTotalFlow);
                    statisticsFlow.setTime(hourString);
                    statisticsFlow.setCreatedTime(time);

                    statisticsFlowList.add(statisticsFlow);
                } catch (Exception userEx) {
                    log.warn("统计用户 {} 小时流量失败，跳过该条: {}", user.getId(), userEx.getMessage());
                }
            }

            if (!statisticsFlowList.isEmpty()) {
                statisticsFlowService.saveBatch(statisticsFlowList);
            }
        } catch (Exception e) {
            log.error("小时流量统计定时任务失败: {}", e.getMessage(), e);
        } finally {
            running.set(false);
        }
    }

}
