-- ============================================================
-- 迁移脚本 v2.6：自定义 API 模型扩展字段
-- 执行：mysql -u root -p --default-character-set=utf8mb4 < migration-v2.6-custom-api-model.sql
-- 说明：
--   1) user_api_config 增加 extra_json，用于保存 API 格式、模型 ID、展示名称、
--      模型系列、上下文窗口、工具调用轮数、图片输入等模型配置；
--   2) 应用启动时也会自动检查并补列，本脚本用于显式升级与验证；
--   3) 脚本幂等，可重复执行，不修改既有数据。
-- ============================================================
-- 选中业务库
USE ai_resume;
-- 统一字符集
SET NAMES utf8mb4;

-- 先删除同名存储过程：MySQL 5.5 不支持 ADD COLUMN IF NOT EXISTS，用「过程内先查再加」实现幂等
DROP PROCEDURE IF EXISTS add_user_api_config_extra;
-- 切换结束符，使过程体的分号不被客户端截断（DELIMITER 行不能带行尾注释）
DELIMITER $$
-- 定义幂等补列过程：只在列不存在时执行 ALTER，重复执行不会报 Duplicate column
CREATE PROCEDURE add_user_api_config_extra()
BEGIN
  -- 先查 information_schema，判断 extra_json 是否已存在
  IF NOT EXISTS (
    SELECT 1 FROM information_schema.columns
    WHERE table_schema = DATABASE()                                    -- 限定当前库，避免误判其他库
      AND table_name = 'user_api_config'                               -- 目标表
      AND column_name = 'extra_json'                                   -- 目标列
  ) THEN
    -- 列为 TEXT 存 JSON 原文；AFTER params_json 保证列顺序与实体/前端展示一致
    ALTER TABLE user_api_config ADD COLUMN extra_json TEXT NULL AFTER params_json;
  END IF;
END$$
-- 恢复默认结束符
DELIMITER ;

-- 调用过程完成补列
CALL add_user_api_config_extra();
-- 用完即删，避免在库中残留临时存储过程
DROP PROCEDURE add_user_api_config_extra;

-- 校验 1：应返回 1
-- 确认 extra_json 列已存在
SELECT COUNT(*) AS extra_json_exists
FROM information_schema.columns
WHERE table_schema = DATABASE()
  AND table_name = 'user_api_config'
  AND column_name = 'extra_json';

-- 校验 2：应返回 16（字段数，v2.0 为 15，v2.6 新增 extra_json）
-- 统计列数，用于确认没有重复加列或漏加
SELECT COUNT(*) AS column_count
FROM information_schema.columns
WHERE table_schema = DATABASE() AND table_name = 'user_api_config';

-- 校验 3：查看当前配置数量与扩展字段情况（允许 NULL）
-- null_extra 统计尚未填写扩展信息的行数，升级后存量数据应全部为 NULL
SELECT COUNT(*) AS total_configs,
       SUM(CASE WHEN extra_json IS NULL THEN 1 ELSE 0 END) AS null_extra
FROM user_api_config;
