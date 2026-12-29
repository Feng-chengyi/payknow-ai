package com.payknow.server.mapper;

import com.payknow.server.entity.ChunkEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * chunks 表 Mapper。
 */
@Mapper
public interface ChunkMapper {

    /** 插入单个片段并回填自增主键。 */
    int insert(ChunkEntity entity);

    /** 批量插入同一文档的片段，按 sequence 顺序写入。 */
    int insertBatch(@Param("chunks") List<ChunkEntity> chunks);

    /** 按所属文档主键查询片段，按 sequence 升序。 */
    List<ChunkEntity> findByDocumentId(@Param("documentId") Long documentId);

    /** 按文档名查询片段，按 sequence 升序。 */
    List<ChunkEntity> findByDocumentName(@Param("documentName") String documentName);

    /** 按 documents.id ASC, chunks.sequence ASC 查询全库片段，保证与 JS Map 插入顺序一致。 */
    List<ChunkEntity> findAllJoinedOrdered();

    /** 统计片段总数。 */
    int countAll();

    /** 删除指定文档的全部片段（用于内容升版后重建）。 */
    int deleteByDocumentId(@Param("documentId") Long documentId);
}
