-- ============================================================
-- 迁移脚本 v1.8：系统配置表（sys_config），用于管理端选择 AI 模型
-- 执行：mysql -u root -p --default-character-set=utf8mb4 < migration-v1.8-ai-settings.sql
-- 说明：
--   1) 应用启动时会自动 CREATE TABLE IF NOT EXISTS，本脚本用于手工部署；
--   2) 可重复执行；
--   3) 初始不写入任何行：ai.model 为空时使用 application.yml 的 ai.model。
-- ============================================================
-- 选中业务库
USE ai_resume;
-- 统一字符集
SET NAMES utf8mb4;

-- 建系统配置表：键值对结构，当前存 ai.model / ai.vendor 等管理端设置
CREATE TABLE IF NOT EXISTS sys_config (
  config_key   VARCHAR(64)  NOT NULL,                           -- 配置项名称（如 ai.model），作为主键
  config_value VARCHAR(500) NOT NULL,                           -- 配置项取值，「厂商:模型」串长度已预留
  updated_at   DATETIME     NOT NULL,                           -- 最后修改时间，便于排查配置变更
  PRIMARY KEY (config_key)                                      -- 键即主键，读取为等值查询
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;  -- 与库内其他表字符集/排序规则保持一致

-- 校验：应返回 1
-- 通过 information_schema 判断建表是否成功，DATABASE() 限定为当前库
SELECT COUNT(*) AS sys_config_table_exists
FROM information_schema.tables
WHERE table_schema = DATABASE() AND table_name = 'sys_config';
