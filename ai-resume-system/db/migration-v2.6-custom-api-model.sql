-- ============================================================
-- 迁移脚本 v2.6：自定义 API 模型扩展字段
-- 执行：mysql -u root -p --default-character-set=utf8mb4 < migration-v2.6-custom-api-model.sql
-- 说明：
--   1) user_api_config 增加 extra_json，用于保存 API 格式、模型 ID、展示名称、
--      模型系列、上下文窗口、工具调用轮数、图片输入等模型配置；
--   2) 应用启动时也会自动检查并补列，本脚本用于显式升级与验证；
--   3) 脚本幂等，可重复执行，不修改既有数据。
-- ============================================================
USE ai_resume;
SET NAMES utf8mb4;

DROP PROCEDURE IF EXISTS add_user_api_config_extra;
DELIMITER $$
CREATE PROCEDURE add_user_api_config_extra()
BEGIN
  IF NOT EXISTS (
    SELECT 1 FROM information_schema.columns
    WHERE table_schema = DATABASE()
      AND table_name = 'user_api_config'
      AND column_name = 'extra_json'
  ) THEN
    ALTER TABLE user_api_config ADD COLUMN extra_json TEXT NULL AFTER params_json;
  END IF;
END$$
DELIMITER ;

CALL add_user_api_config_extra();
DROP PROCEDURE add_user_api_config_extra;

-- 校验 1：应返回 1
SELECT COUNT(*) AS extra_json_exists
FROM information_schema.columns
WHERE table_schema = DATABASE()
  AND table_name = 'user_api_config'
  AND column_name = 'extra_json';

-- 校验 2：应返回 16（字段数，v2.0 为 15，v2.6 新增 extra_json）
SELECT COUNT(*) AS column_count
FROM information_schema.columns
WHERE table_schema = DATABASE() AND table_name = 'user_api_config';

-- 校验 3：查看当前配置数量与扩展字段情况（允许 NULL）
SELECT COUNT(*) AS total_configs,
       SUM(CASE WHEN extra_json IS NULL THEN 1 ELSE 0 END) AS null_extra
FROM user_api_config;
