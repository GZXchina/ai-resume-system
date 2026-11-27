-- ============================================================
-- 迁移脚本 v2.7：分析任务记录本次使用的模型
-- 执行：mysql -u root -p --default-character-set=utf8mb4 < migration-v2.7-task-model.sql
-- 说明：
--   1) analysis_task 增加 model，记录学生发起分析时选择的模型；
--      为空表示沿用管理端/配置里的默认模型；
--   2) 应用启动时也会自动检查并补列，本脚本用于显式升级与验证；
--   3) 脚本幂等，可重复执行，不修改既有数据。
-- ============================================================
-- 选中业务库
USE ai_resume;
-- 统一字符集
SET NAMES utf8mb4;

-- 先删同名过程：MySQL 5.5 无 ADD COLUMN IF NOT EXISTS，只能靠过程内判断实现幂等
DROP PROCEDURE IF EXISTS add_analysis_task_model;
-- 切换结束符，避免过程体分号被提前截断（DELIMITER 行不能带行尾注释）
DELIMITER $$
-- 定义幂等补列过程：model 列不存在时才 ALTER
CREATE PROCEDURE add_analysis_task_model()
BEGIN
  -- 查询 information_schema 判断列是否已存在，作为幂等的唯一依据
  IF NOT EXISTS (
    SELECT 1 FROM information_schema.columns
    WHERE table_schema = DATABASE()                                    -- 限定当前库
      AND table_name = 'analysis_task'                                 -- 目标表
      AND column_name = 'model'                                        -- 目标列
  ) THEN
    -- 允许 NULL：历史任务没有记录模型，留空即代表「沿用默认模型」
    ALTER TABLE analysis_task ADD COLUMN model VARCHAR(80) NULL AFTER mode;
  END IF;
END$$
-- 恢复默认结束符
DELIMITER ;

-- 执行补列
CALL add_analysis_task_model();
-- 删除临时过程，保持库结构干净
DROP PROCEDURE add_analysis_task_model;

-- 校验 1：应返回 1
-- 确认 model 列已建立
SELECT COUNT(*) AS model_column_exists
FROM information_schema.columns
WHERE table_schema = DATABASE()
  AND table_name = 'analysis_task'
  AND column_name = 'model';

-- 校验 2：查看近期任务使用的模型分布（允许 NULL）
-- COALESCE 把空值显示为「(默认)」，建表后已有任务都会归到该组
SELECT COALESCE(model, '(默认)') AS used_model, COUNT(*) AS task_count
FROM analysis_task
GROUP BY COALESCE(model, '(默认)')
ORDER BY task_count DESC;
