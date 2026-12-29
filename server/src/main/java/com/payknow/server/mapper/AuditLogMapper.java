package com.payknow.server.mapper;

import com.payknow.server.entity.AuditLogEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;
import java.util.List;

/**
 * audit_logs 表 Mapper（append-only，只提供插入与查询）。
 */
@Mapper
public interface AuditLogMapper {

    /** 追加一条审计日志并回填自增主键。 */
    int insert(AuditLogEntity entity);

    /** 查询最近 N 条审计日志。 */
    List<AuditLogEntity> findRecent(@Param("limit") int limit);

    /** 统计审计日志总数。 */
    int countAll();

    /** 按 actor / 时间区间 / action 条件分页查询，按 id 降序。 */
    List<AuditLogEntity> findByFilter(@Param("actor") String actor,
                                      @Param("from") LocalDateTime from,
                                      @Param("to") LocalDateTime to,
                                      @Param("action") String action,
                                      @Param("limit") int limit,
                                      @Param("offset") int offset);

    /** 按同样条件统计总数，供分页 total 使用。 */
    int countByFilter(@Param("actor") String actor,
                      @Param("from") LocalDateTime from,
                      @Param("to") LocalDateTime to,
                      @Param("action") String action);
}
