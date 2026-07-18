-- 库存流水先增加可空的业务明细来源，兼容 V1 已存在且无明细主键的历史流水。
ALTER TABLE `store_inventory_ledger`
    ADD COLUMN `source_item_id` BIGINT NULL COMMENT '触发本条流水的入库或出库明细主键；导入、调整等无明细来源时可为空';

-- MySQL 唯一索引允许多条 NULL；非空明细来源在同一操作来源下只能生成一条流水。
ALTER TABLE `store_inventory_ledger`
    ADD UNIQUE INDEX `uk_store_inventory_ledger_operation_source_item`
        (`operation_source`, `source_item_id`);
