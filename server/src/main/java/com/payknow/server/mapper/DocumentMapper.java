package com.payknow.server.mapper;

import com.payknow.server.entity.DocumentEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * documents 表 Mapper。
 *
 * <p>SQL 统一放在 resources/mapper/DocumentMapper.xml，便于与两版 DDL 对照核查。
 */
@Mapper
public interface DocumentMapper {

    /** 插入文档并回填自增主键。 */
    int insert(DocumentEntity entity);

    /** 同名文档内容变化时升版更新。 */
    int updateByName(DocumentEntity entity);

    /** 按文件名唯一键查询。 */
    DocumentEntity findByName(@Param("name") String name);

    /** 按主键查询。 */
    DocumentEntity findById(@Param("id") Long id);

    /** 按场景查询文档，按文件名排序。 */
    List<DocumentEntity> findByScene(@Param("scene") String scene);

    /** 查询全部文档（服务端内部使用，如幂等种子）。 */
    List<DocumentEntity> findAll();

    /** 按服务端角色允许列表查询可见文档（忽略请求体 role）。 */
    List<DocumentEntity> findAllVisible(@Param("allowed") List<String> allowed);

    /** 按主键与可见范围查询文档，越权返回 null。 */
    DocumentEntity findByIdVisible(@Param("id") Long id, @Param("allowed") List<String> allowed);

    /** 仅删除当前角色可见文档，用于 replace 模式。 */
    int deleteVisible(@Param("allowed") List<String> allowed);

    /** 统计文档总数。 */
    int countAll();

    /** 按文件名删除（级联删除 chunks）。 */
    int deleteByName(@Param("name") String name);
}
