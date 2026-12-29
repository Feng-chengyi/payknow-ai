package com.payknow.server.mapper;

import com.payknow.server.entity.QaRecordEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * qa_records 表 Mapper。
 */
@Mapper
public interface QaRecordMapper {

    /** 插入问答记录并回填自增主键。 */
    int insert(QaRecordEntity entity);

    /** 按主键查询。 */
    QaRecordEntity findById(@Param("id") Long id);

    /** 查询最近 N 条记录。 */
    List<QaRecordEntity> findRecent(@Param("limit") int limit);

    /** 统计问答记录总数。 */
    int countAll();

    /** 查询指定用户最近 N 条记录。 */
    List<QaRecordEntity> findByUser(@Param("userId") String userId, @Param("limit") int limit);

    /** 统计指定模型状态的记录数。 */
    int countByModelStatus(@Param("modelStatus") String modelStatus);
}
