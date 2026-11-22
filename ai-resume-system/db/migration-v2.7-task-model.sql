-- ============================================================
-- 迁移脚本 v2.7：分析任务记录本次使用的模型
-- 执行：mysql -u root -p --default-character-set=utf8mb4 < migration-v2.7-task-model.sql
-- 说明：
--   1) analysis_task 增加 model，记录学生发起分析时选择的模型；
--      为空表示沿用管理端/配置里的默认模型；
--   2) 应用启动时也会自动检查并补列，本脚本用于显式升级与验证；
--   3) 脚本幂等，可重复执行，不修改既有数据。
-- ============================================================
USE ai_resume;
SET NAMES utf8mb4;

DROP PROCEDURE IF EXISTS add_analysis_task_model;
DELIMITER $$
CREATE PROCEDURE add_analysis_task_model()
BEGIN
  IF NOT EXISTS (
    SELECT 1 FROM information_schema.columns
    WHERE table_schema = DATABASE()
      AND table_name = 'analysis_task'
      AND column_name = 'model'
  ) THEN
    ALTER TABLE analysis_task ADD COLUMN model VARCHAR(80) NULL AFTER mode;
  END IF;
END$$
DELIMITER ;

CALL add_analysis_task_model();
DROP PROCEDURE add_analysis_task_model;

-- 校验 1：应返回 1
SELECT COUNT(*) AS model_column_exists
FROM information_schema.columns
WHERE table_schema = DATABASE()
  AND table_name = 'analysis_task'
  AND column_name = 'model';

-- 校验 2：查看近期任务使用的模型分布（允许 NULL）
SELECT COALESCE(model, '(默认)') AS used_model, COUNT(*) AS task_count
FROM analysis_task
GROUP BY COALESCE(model, '(默认)')
ORDER BY task_count DESC;
