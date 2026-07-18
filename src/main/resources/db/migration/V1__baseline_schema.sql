-- PaiSmart 当前 MySQL 结构基线。
-- 本文件以 29 个生产 JPA 实体为准，并保持迁移内容完全自包含。

CREATE TABLE `business_roles` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '业务角色自增主键，仅用于系统内部关联',
    `code` VARCHAR(80) NOT NULL COMMENT '业务角色稳定编码，在权限分配中唯一使用',
    `name` VARCHAR(80) NOT NULL COMMENT '业务角色展示名称',
    `active` BIT NOT NULL COMMENT '角色是否启用：1 启用，0 停用',
    `system_role` BIT NOT NULL COMMENT '是否为系统内置角色：1 是，0 否',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_business_roles_code` (`code`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='业务角色表，聚合可分配给用户的功能权限';

CREATE TABLE `permissions` (
    `code` VARCHAR(120) NOT NULL COMMENT '权限稳定编码，作为权限目录主键',
    `system_code` VARCHAR(40) NOT NULL COMMENT '权限所属系统编码，例如 STORE 或 RAG',
    `module_name` VARCHAR(60) NOT NULL COMMENT '权限所属功能模块名称',
    `operation` VARCHAR(40) NOT NULL COMMENT '权限操作类型，例如 READ、CREATE 或 UPDATE',
    `description` VARCHAR(200) NOT NULL COMMENT '权限用途的可读说明',
    PRIMARY KEY (`code`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='功能权限目录表，定义系统可授权的稳定权限项';

CREATE TABLE `users` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '用户自增主键，仅用于系统内部关联',
    `username` VARCHAR(255) NOT NULL COMMENT '用户登录名，全局唯一',
    `password` VARCHAR(255) NOT NULL COMMENT '用户密码的不可逆哈希值，不保存明文',
    `role` ENUM('ADMIN','USER') NOT NULL COMMENT '基础角色：ADMIN 管理员，USER 普通用户',
    `org_tags` VARCHAR(255) NULL COMMENT '用户所属组织标签列表，多个标签以逗号分隔',
    `primary_org` VARCHAR(255) NULL COMMENT '用户主组织标签，用于默认组织上下文',
    `created_at` DATETIME(6) NULL COMMENT '用户创建时间，由 Hibernate 写入',
    `updated_at` DATETIME(6) NULL COMMENT '用户最后更新时间，由 Hibernate 写入',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_users_username` (`username`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='系统用户表，保存登录身份和组织归属';

CREATE TABLE `chunk_info` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '文件分块自增主键，仅用于系统内部关联',
    `file_md5` VARCHAR(32) NOT NULL COMMENT '原文件 MD5 摘要，用于归并同一文件的分块',
    `chunk_index` INT NOT NULL COMMENT '分块在原文件中的零基顺序号',
    `chunk_md5` VARCHAR(32) NOT NULL COMMENT '分块内容 MD5 摘要，用于完整性校验',
    `storage_path` VARCHAR(255) NOT NULL COMMENT '分块文件的存储路径或对象位置',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_file_md5_chunk_index` (`file_md5`, `chunk_index`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='文件分块元数据表，记录上传分块的顺序、摘要和存储位置';

CREATE TABLE `document_vectors` (
    `vector_id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '文档向量记录自增主键',
    `file_md5` VARCHAR(32) NOT NULL COMMENT '原文件 MD5 摘要，用于关联文件元数据',
    `chunk_id` INT NOT NULL COMMENT '文本分块序号，用于定位原文块',
    `text_content` LONGTEXT NULL COMMENT '参与向量化的文本分块原文',
    `page_number` INT NULL COMMENT '文本所在原文件页码；无法定位页码时为空',
    `anchor_text` VARCHAR(512) NULL COMMENT '用于引用预览和页面定位的锚点文本',
    `model_version` VARCHAR(32) NULL COMMENT '生成该记录时使用的向量模型版本',
    `user_id` VARCHAR(64) NOT NULL COMMENT '上传用户业务标识，与文件权限上下文保持一致',
    `org_tag` VARCHAR(50) NULL COMMENT '文件所属组织标签，用于组织级访问控制',
    `is_public` BIT NOT NULL COMMENT '文件是否公开：1 公开，0 仅授权范围可见',
    PRIMARY KEY (`vector_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='文档向量元数据表，保存文本块及其检索和权限上下文';

CREATE TABLE `file_upload` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '上传记录自增主键',
    `file_md5` VARCHAR(32) NOT NULL COMMENT '上传文件 MD5 摘要，用于用户范围内去重',
    `file_name` VARCHAR(255) NULL COMMENT '用户上传时的原始文件名',
    `total_size` BIGINT NOT NULL COMMENT '文件总大小，单位为字节',
    `status` INT NOT NULL COMMENT '上传状态：0 上传中，1 已完成，2 合并中',
    `user_id` VARCHAR(64) NOT NULL COMMENT '上传用户业务标识',
    `org_tag` VARCHAR(255) NULL COMMENT '文件所属组织标签，用于组织级权限控制',
    `is_public` BIT NOT NULL COMMENT '文件是否公开：1 公开，0 仅授权范围可见',
    `estimated_embedding_tokens` BIGINT NULL COMMENT '向量化前估算的 Embedding token 数量',
    `estimated_chunk_count` INT NULL COMMENT '向量化前估算的文本分块数量',
    `actual_embedding_tokens` BIGINT NULL COMMENT '向量化完成后的实际 Embedding token 数量',
    `actual_chunk_count` INT NULL COMMENT '向量化完成后的实际文本分块数量',
    `vectorization_status` VARCHAR(32) NULL COMMENT '向量化状态：PENDING、PROCESSING、COMPLETED 或 FAILED',
    `vectorization_error_message` VARCHAR(1000) NULL COMMENT '向量化失败原因；成功或未失败时为空',
    `created_at` DATETIME(6) NULL COMMENT '上传记录创建时间，由 Hibernate 写入',
    `merged_at` DATETIME(6) NULL COMMENT '文件合并或上传记录最后更新时间，由 Hibernate 写入',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_file_upload_md5_user` (`file_md5`, `user_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='文件上传记录表，保存分块上传、合并和向量化进度';

CREATE TABLE `model_provider_configs` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '模型供应商配置自增主键',
    `config_scope` VARCHAR(32) NOT NULL COMMENT '配置作用域，例如 CHAT 或 EMBEDDING',
    `provider_code` VARCHAR(64) NOT NULL COMMENT '模型供应商稳定编码',
    `display_name` VARCHAR(128) NOT NULL COMMENT '模型供应商展示名称',
    `api_style` VARCHAR(64) NOT NULL COMMENT '接口协议风格，例如 OPENAI_COMPATIBLE',
    `api_base_url` VARCHAR(512) NOT NULL COMMENT '模型服务 API 基础地址',
    `model_name` VARCHAR(255) NOT NULL COMMENT '调用模型服务时使用的模型名称',
    `api_key_ciphertext` VARCHAR(2048) NULL COMMENT 'API Key 密文；不得保存明文密钥',
    `embedding_dimension` INT NULL COMMENT 'Embedding 模型向量维度；非向量模型时为空',
    `enabled` BIT NOT NULL COMMENT '配置是否可用：1 可用，0 停用',
    `active` BIT NOT NULL COMMENT '是否为当前作用域生效配置：1 生效，0 非生效',
    `updated_by` VARCHAR(255) NOT NULL COMMENT '最后更新配置的用户标识',
    `created_at` DATETIME(6) NULL COMMENT '配置创建时间，由 Hibernate 写入',
    `updated_at` DATETIME(6) NULL COMMENT '配置最后更新时间，由 Hibernate 写入',
    PRIMARY KEY (`id`),
    KEY `idx_model_provider_scope` (`config_scope`),
    UNIQUE KEY `idx_model_provider_scope_provider` (`config_scope`, `provider_code`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='模型供应商配置表，保存不同调用作用域的加密连接配置';

CREATE TABLE `rate_limit_configs` (
    `config_key` VARCHAR(64) NOT NULL COMMENT '限流配置稳定键，作为配置主键',
    `single_max` INT NULL COMMENT '单窗口允许的最大请求次数',
    `single_window_seconds` BIGINT NULL COMMENT '单窗口长度，单位为秒',
    `minute_max` BIGINT NULL COMMENT '分钟级窗口允许的最大请求次数',
    `minute_window_seconds` BIGINT NULL COMMENT '分钟级窗口长度，单位为秒',
    `day_max` BIGINT NULL COMMENT '日级窗口允许的最大请求次数',
    `day_window_seconds` BIGINT NULL COMMENT '日级窗口长度，单位为秒',
    `updated_by` VARCHAR(255) NOT NULL COMMENT '最后更新配置的用户标识',
    `created_at` DATETIME(6) NULL COMMENT '配置创建时间，由 Hibernate 写入',
    `updated_at` DATETIME(6) NULL COMMENT '配置最后更新时间，由 Hibernate 写入',
    PRIMARY KEY (`config_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='请求限流配置表，保存各时间窗口的阈值';

CREATE TABLE `recharge_packages` (
    `id` INT NOT NULL AUTO_INCREMENT COMMENT '充值套餐自增主键',
    `package_name` VARCHAR(128) NOT NULL COMMENT '充值套餐展示名称',
    `package_price` BIGINT NOT NULL COMMENT '套餐价格，单位为分',
    `package_desc` TEXT NULL COMMENT '套餐说明文本',
    `package_benefit` TEXT NULL COMMENT '套餐包含的权益说明',
    `llm_token` BIGINT NOT NULL COMMENT '套餐包含的 LLM token 数量',
    `embedding_token` BIGINT NOT NULL COMMENT '套餐包含的 Embedding token 数量',
    `enabled` BIT NOT NULL COMMENT '套餐是否启用：1 启用，0 停用',
    `deleted` BIT NOT NULL COMMENT '逻辑删除标记：1 已删除，0 未删除',
    `sort_order` INT NOT NULL COMMENT '展示排序值，数值越小越靠前',
    `created_at` DATETIME(6) NULL COMMENT '套餐创建时间，由 Hibernate 写入',
    `updated_at` DATETIME(6) NULL COMMENT '套餐最后更新时间，由 Hibernate 写入',
    PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='充值套餐表，保存价格和可增加的模型 token 权益';

CREATE TABLE `store_inbound_order` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '入库单自增主键，仅用于系统内部关联',
    `order_no` VARCHAR(64) NOT NULL COMMENT '入库单业务编号，用于库存流水追溯',
    `inbound_type` ENUM('INITIAL','OTHER','PROFIT','PURCHASE','RETURN') NOT NULL COMMENT '入库类型：PURCHASE 采购，RETURN 退货，PROFIT 盘盈，INITIAL 初始化，OTHER 其他',
    `status` ENUM('CANCELLED','CONFIRMED','DRAFT') NOT NULL COMMENT '入库状态：DRAFT 草稿，CONFIRMED 已入库，CANCELLED 已取消',
    `supplier` VARCHAR(128) NULL COMMENT '供应商文本快照，当前阶段不关联供应商档案',
    `remark` VARCHAR(512) NULL COMMENT '入库单备注，用于记录采购单、批次或人工说明',
    `confirmed_by` VARCHAR(64) NULL COMMENT '确认入库操作人的用户标识',
    `confirmed_at` DATETIME(6) NULL COMMENT '确认入库时间，库存增加和流水写入以此为准',
    `cancelled_by` VARCHAR(64) NULL COMMENT '取消草稿入库单的操作人标识',
    `cancelled_at` DATETIME(6) NULL COMMENT '取消草稿入库单的时间；已确认单据不能取消',
    `created_by` VARCHAR(64) NULL COMMENT '创建入库单的用户标识',
    `created_at` DATETIME(6) NULL COMMENT '入库单创建时间，由 Hibernate 写入',
    `updated_at` DATETIME(6) NULL COMMENT '入库单最后更新时间，由 Hibernate 写入',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_store_inbound_order_no` (`order_no`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='眼镜店入库单主表，保存采购、退货、盘盈和初始化入库单据';

CREATE TABLE `store_inventory_ledger` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '库存流水自增主键，仅用于系统内部关联',
    `product_sku` VARCHAR(64) NOT NULL COMMENT '发生库存变化的商品 SKU',
    `warehouse_code` VARCHAR(64) NOT NULL COMMENT '仓库编码，当前单仓阶段固定为 DEFAULT',
    `change_type` ENUM('ADJUST','CANCEL','INBOUND','OUTBOUND','REVERSE') NOT NULL COMMENT '变化类型：INBOUND 入库，OUTBOUND 出库，ADJUST 调整，REVERSE 红冲，CANCEL 取消',
    `business_order_no` VARCHAR(64) NOT NULL COMMENT '触发变化的入库单、出库单或账单业务编号',
    `quantity_before` INT NOT NULL COMMENT '变化前库存数量，单位为商品库存单位',
    `change_quantity` INT NOT NULL COMMENT '本次变化数量，入库为正数，出库为负数',
    `quantity_after` INT NOT NULL COMMENT '变化后库存数量，单位为商品库存单位',
    `operator` VARCHAR(64) NULL COMMENT '执行库存变化的用户标识',
    `operated_at` DATETIME(6) NOT NULL COMMENT '库存变化发生时间，流水按此时间排序',
    `operation_source` ENUM('IMPORT','INBOUND_ORDER','OUTBOUND_ORDER','SALES_BILL','SYSTEM') NOT NULL COMMENT '操作来源：入库单、出库单、销售账单、导入或系统任务',
    `remark` VARCHAR(512) NULL COMMENT '库存流水的额外业务说明',
    PRIMARY KEY (`id`),
    KEY `idx_store_inventory_ledger_sku` (`product_sku`),
    KEY `idx_store_inventory_ledger_order_no` (`business_order_no`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='眼镜店库存流水表，保存每次库存变化前后的数量和来源';

CREATE TABLE `store_inventory_stock` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '库存现存量自增主键，仅用于系统内部关联',
    `product_sku` VARCHAR(64) NOT NULL COMMENT '商品 SKU，关联商品档案的业务唯一编码',
    `warehouse_code` VARCHAR(64) NOT NULL COMMENT '仓库编码，当前单仓阶段固定为 DEFAULT',
    `current_quantity` INT NOT NULL COMMENT '当前库存数量，是出库校验的权威值',
    `available_quantity` INT NOT NULL COMMENT '可用库存数量，当前阶段默认等于当前库存',
    `safe_stock` INT NOT NULL COMMENT '安全库存数量，低于该值时触发低库存提醒',
    `last_inbound_at` DATETIME(6) NULL COMMENT '最近一次确认入库时间',
    `last_outbound_at` DATETIME(6) NULL COMMENT '最近一次确认出库时间',
    `status` ENUM('DISABLED','LOW_STOCK','NORMAL','OUT_OF_STOCK') NOT NULL COMMENT '库存状态：NORMAL 正常，LOW_STOCK 低库存，OUT_OF_STOCK 缺货，DISABLED 停用',
    `updated_at` DATETIME(6) NULL COMMENT '库存记录最后更新时间，由 Hibernate 写入',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_store_inventory_stock_sku_warehouse` (`product_sku`, `warehouse_code`),
    KEY `idx_store_inventory_stock_sku` (`product_sku`),
    KEY `idx_store_inventory_stock_status` (`status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='眼镜店库存现存量表，保存单仓各商品的当前数量和安全库存';

CREATE TABLE `store_outbound_order` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '出库单自增主键，仅用于系统内部关联',
    `order_no` VARCHAR(64) NOT NULL COMMENT '出库单业务编号，用于库存流水追溯',
    `outbound_type` ENUM('DEFICIT','INTERNAL','LOSS','OTHER','RETURN','SALE') NOT NULL COMMENT '出库类型：SALE 销售，LOSS 报损，RETURN 退货，DEFICIT 盘亏，INTERNAL 内部领用，OTHER 其他',
    `status` ENUM('CANCELLED','CONFIRMED','DRAFT') NOT NULL COMMENT '出库状态：DRAFT 草稿，CONFIRMED 已出库，CANCELLED 已取消',
    `related_bill_no` VARCHAR(64) NULL COMMENT '关联销售账单号，从账单自动出库时用于追溯',
    `remark` VARCHAR(512) NULL COMMENT '出库单备注，用于记录报损原因或人工说明',
    `confirmed_by` VARCHAR(64) NULL COMMENT '确认出库操作人的用户标识',
    `confirmed_at` DATETIME(6) NULL COMMENT '确认出库时间，库存扣减和流水写入以此为准',
    `cancelled_by` VARCHAR(64) NULL COMMENT '取消草稿出库单的操作人标识',
    `cancelled_at` DATETIME(6) NULL COMMENT '取消草稿出库单的时间；已确认单据不能取消',
    `created_by` VARCHAR(64) NULL COMMENT '创建出库单的用户标识',
    `created_at` DATETIME(6) NULL COMMENT '出库单创建时间，由 Hibernate 写入',
    `updated_at` DATETIME(6) NULL COMMENT '出库单最后更新时间，由 Hibernate 写入',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_store_outbound_order_no` (`order_no`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='眼镜店出库单主表，保存销售、报损、退货和盘亏出库单据';

CREATE TABLE `store_product` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '商品档案自增主键，仅用于系统内部关联',
    `sku` VARCHAR(64) NOT NULL COMMENT '商品唯一 SKU，入库、出库、账单和 AI 查询均以此识别',
    `name` VARCHAR(128) NOT NULL COMMENT '商品展示名称',
    `category` ENUM('ACCESSORY','CARE_SOLUTION','CONTACT_LENS','FRAME','LENS','OTHER','SUNGLASSES') NOT NULL COMMENT '商品分类：镜框、镜片、太阳镜、隐形眼镜、护理液、配件或其他',
    `brand` VARCHAR(128) NULL COMMENT '商品品牌，用于列表筛选和商品说明匹配',
    `model` VARCHAR(128) NULL COMMENT '厂商或门店内部型号，可重复',
    `barcode` VARCHAR(128) NULL COMMENT '商品条码预留值，当前阶段仅保存不驱动扫码设备',
    `specification` VARCHAR(512) NULL COMMENT '商品规格参数快照，例如尺寸、包装规格或容量',
    `color` VARCHAR(64) NULL COMMENT '商品颜色，主要用于镜框和太阳镜',
    `material` VARCHAR(128) NULL COMMENT '商品材质，例如 TR90、钛或树脂',
    `unit` ENUM('BOTTLE','BOX','ITEM','PAIR','PIECE') NOT NULL COMMENT '库存单位：PAIR 副，PIECE 片，BOX 盒，BOTTLE 瓶，ITEM 个',
    `purchase_price` DECIMAL(12,2) NULL COMMENT '采购单价，单位为元，保留两位小数',
    `retail_price` DECIMAL(12,2) NULL COMMENT '零售标价，单位为元，保留两位小数',
    `supplier` VARCHAR(128) NULL COMMENT '默认供应商名称文本，当前阶段不关联供应商档案',
    `safe_stock` INT NOT NULL COMMENT '安全库存数量，低于该值时进入低库存提醒',
    `status` ENUM('DELISTED','DISABLED','ENABLED','OUT_OF_STOCK') NOT NULL COMMENT '商品状态：ENABLED 启用，DISABLED 停用，OUT_OF_STOCK 缺货，DELISTED 下架',
    `created_by` VARCHAR(64) NULL COMMENT '创建商品档案的用户标识',
    `updated_by` VARCHAR(64) NULL COMMENT '最后更新商品档案的用户标识',
    `created_at` DATETIME(6) NULL COMMENT '商品档案创建时间，由 Hibernate 写入',
    `updated_at` DATETIME(6) NULL COMMENT '商品档案最后更新时间，由 Hibernate 写入',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_store_product_sku` (`sku`),
    KEY `idx_store_product_category` (`category`),
    KEY `idx_store_product_status` (`status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='眼镜店商品档案表，作为库存和业务单据引用的权威主数据';

CREATE TABLE `store_sales_bill` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '销售账单自增主键，仅用于系统内部关联',
    `bill_no` VARCHAR(64) NOT NULL COMMENT '账单业务编号，用于查询、出库关联和审计追溯',
    `customer_name` VARCHAR(64) NOT NULL COMMENT '客户姓名快照，不建立独立客户档案',
    `customer_phone` VARCHAR(32) NOT NULL COMMENT '客户手机号，用于区分同名客户和查询配镜历史',
    `purchase_date` DATE NOT NULL COMMENT '门店实际成交日期',
    `left_myopia_degree` DECIMAL(6,2) NULL COMMENT '左眼近视度数，单位为度数值，页面组合展示',
    `left_astigmatism` DECIMAL(6,2) NULL COMMENT '左眼散光度数，单位为度数值，页面组合展示',
    `left_axis` INT NULL COMMENT '左眼轴位，单位为度，通常范围 0 到 180',
    `right_myopia_degree` DECIMAL(6,2) NULL COMMENT '右眼近视度数，单位为度数值，页面组合展示',
    `right_astigmatism` DECIMAL(6,2) NULL COMMENT '右眼散光度数，单位为度数值，页面组合展示',
    `right_axis` INT NULL COMMENT '右眼轴位，单位为度，通常范围 0 到 180',
    `pupillary_distance` DECIMAL(6,2) NULL COMMENT '瞳距，单位为毫米',
    `frame_model` VARCHAR(128) NULL COMMENT '本次配镜选择的镜框型号快照',
    `lens_model` VARCHAR(128) NULL COMMENT '本次配镜选择的镜片型号快照',
    `payment_amount` DECIMAL(12,2) NULL COMMENT '应付金额，单位为元，当前阶段人工录入',
    `discount_amount` DECIMAL(12,2) NULL COMMENT '优惠金额，单位为元，当前阶段人工录入',
    `actual_amount` DECIMAL(12,2) NULL COMMENT '实收金额，单位为元，当前阶段人工录入',
    `payment_method` ENUM('ALIPAY','BANK_CARD','CASH','OTHER','WECHAT') NULL COMMENT '支付方式：现金、微信、支付宝、银行卡或其他',
    `salesperson` VARCHAR(64) NULL COMMENT '销售员姓名或账号快照',
    `optometrist` VARCHAR(64) NULL COMMENT '验光师姓名或账号快照',
    `remark` VARCHAR(512) NULL COMMENT '账单备注，用于记录复配、售后或人工说明',
    `created_by` VARCHAR(64) NULL COMMENT '创建账单的用户标识',
    `updated_by` VARCHAR(64) NULL COMMENT '最后修改账单的用户标识',
    `created_at` DATETIME(6) NULL COMMENT '账单创建时间，由 Hibernate 写入',
    `updated_at` DATETIME(6) NULL COMMENT '账单最后更新时间，由 Hibernate 写入',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_store_sales_bill_no` (`bill_no`),
    KEY `idx_store_sales_bill_no` (`bill_no`),
    KEY `idx_store_sales_bill_phone` (`customer_phone`),
    KEY `idx_store_sales_bill_purchase_date` (`purchase_date`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='眼镜店销售账单表，同时作为客户每次配镜历史的权威数据来源';

CREATE TABLE `store_sales_bill_change_log` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '账单修改记录自增主键',
    `bill_id` BIGINT NOT NULL COMMENT '被修改销售账单的主键 ID',
    `bill_no` VARCHAR(64) NOT NULL COMMENT '被修改销售账单的业务编号',
    `before_snapshot` VARCHAR(1024) NOT NULL COMMENT '修改前关键字段摘要',
    `after_snapshot` VARCHAR(1024) NOT NULL COMMENT '修改后关键字段摘要',
    `changed_by` VARCHAR(64) NULL COMMENT '执行修改的用户标识',
    `changed_at` DATETIME(6) NULL COMMENT '修改发生时间，由 Hibernate 写入',
    PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='销售账单修改记录表，保存关键字段变更的前后摘要';

CREATE TABLE `user_daily_chat_count` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '每日对话计数记录自增主键',
    `user_id` VARCHAR(50) NOT NULL COMMENT '用户业务标识',
    `record_date` DATE NOT NULL COMMENT '计数所属自然日',
    `chat_request_count` BIGINT NOT NULL COMMENT '该用户当天累计对话请求次数',
    `created_at` DATETIME(6) NOT NULL COMMENT '计数记录创建时间，由 Hibernate 写入',
    `updated_at` DATETIME(6) NOT NULL COMMENT '计数记录最后更新时间，由 Hibernate 写入',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_user_date` (`user_id`, `record_date`),
    KEY `idx_record_date` (`record_date`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='用户每日对话次数表，用于日级请求配额统计';

CREATE TABLE `user_token_record` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT 'Token 变动记录自增主键',
    `user_id` VARCHAR(255) NOT NULL COMMENT '发生 Token 变动的用户业务标识',
    `record_date` DATE NOT NULL COMMENT 'Token 变动所属自然日',
    `token_type` ENUM('EMBEDDING','LLM') NOT NULL COMMENT 'Token 类型：LLM 或 EMBEDDING',
    `change_type` ENUM('CONSUME','INCREASE') NOT NULL COMMENT '变动类型：INCREASE 增加，CONSUME 消耗',
    `amount` BIGINT NOT NULL COMMENT '本次变动数量，使用非负 token 数量记录',
    `balance_before` BIGINT NULL COMMENT '变动前 Token 余额',
    `balance_after` BIGINT NULL COMMENT '变动后 Token 余额',
    `reason` VARCHAR(500) NULL COMMENT '变动业务原因说明',
    `remark` VARCHAR(500) NULL COMMENT '订单号、对话 ID 等补充追溯信息',
    `request_count` BIGINT NOT NULL COMMENT '本次业务包含的上游 API 请求次数',
    `created_at` DATETIME(6) NULL COMMENT 'Token 变动记录创建时间，由 Hibernate 写入',
    PRIMARY KEY (`id`),
    KEY `idx_user_date` (`user_id`, `record_date`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='用户 Token 变动流水表，记录增加、消耗和余额变化';

CREATE TABLE `role_permissions` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '角色权限关系自增主键',
    `role_id` BIGINT NOT NULL COMMENT '业务角色主键 ID',
    `permission_code` VARCHAR(120) NOT NULL COMMENT '功能权限稳定编码',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_role_permissions_role_permission` (`role_id`, `permission_code`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='角色权限关系表，记录业务角色包含的功能权限';

CREATE TABLE `user_business_roles` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '用户角色关系自增主键',
    `user_id` BIGINT NOT NULL COMMENT '用户主键 ID',
    `role_id` BIGINT NOT NULL COMMENT '业务角色主键 ID',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_user_business_roles_user_role` (`user_id`, `role_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='用户业务角色关系表，记录用户获得的业务角色';

CREATE TABLE `user_permission_overrides` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '用户权限覆盖记录自增主键',
    `user_id` BIGINT NOT NULL COMMENT '用户主键 ID',
    `permission_code` VARCHAR(120) NOT NULL COMMENT '被单独授予或拒绝的功能权限编码',
    `effect` ENUM('DENY','GRANT') NOT NULL COMMENT '覆盖效果：GRANT 额外授予，DENY 明确拒绝且优先',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_user_permission_overrides_user_permission` (`user_id`, `permission_code`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='用户级权限覆盖表，保存额外授予或明确拒绝';

CREATE TABLE `conversation_sessions` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '持久会话自增主键',
    `user_id` BIGINT NOT NULL COMMENT '会话所属用户主键 ID',
    `conversation_id` VARCHAR(64) NOT NULL COMMENT '跨消息使用的逻辑会话唯一标识',
    `title` VARCHAR(255) NULL COMMENT '会话展示标题',
    `status` ENUM('ACTIVE','ARCHIVED') NOT NULL COMMENT '会话状态：ACTIVE 活跃，ARCHIVED 已归档',
    `created_at` DATETIME(6) NULL COMMENT '会话创建时间，由 Hibernate 写入',
    `updated_at` DATETIME(6) NULL COMMENT '会话最后更新时间，由 Hibernate 写入',
    PRIMARY KEY (`id`),
    UNIQUE KEY `idx_cs_conversation_id` (`conversation_id`),
    KEY `idx_cs_user_id` (`user_id`),
    KEY `idx_cs_status` (`status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='持久会话主表，保存用户会话标题和归档状态';

CREATE TABLE `conversations` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '对话消息记录自增主键',
    `user_id` BIGINT NOT NULL COMMENT '消息所属用户主键 ID',
    `question` TEXT NOT NULL COMMENT '用户提问原文',
    `answer` TEXT NOT NULL COMMENT '系统回答原文',
    `conversation_id` VARCHAR(64) NULL COMMENT '逻辑会话标识，用于串联同一会话的消息',
    `reference_mappings_json` LONGTEXT NULL COMMENT '回答引用映射的 JSON 文本，用于历史引用预览',
    `timestamp` DATETIME(6) NULL COMMENT '对话记录创建时间，由 Hibernate 写入',
    PRIMARY KEY (`id`),
    KEY `idx_user_id` (`user_id`),
    KEY `idx_timestamp` (`timestamp`),
    KEY `idx_conversation_id` (`conversation_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='持久对话消息表，保存问答正文、会话关联和引用映射';

CREATE TABLE `invite_codes` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '邀请码自增主键',
    `code` VARCHAR(64) NOT NULL COMMENT '邀请码明文编码，全局唯一',
    `max_uses` INT NOT NULL COMMENT '邀请码允许使用的最大次数',
    `used_count` INT NOT NULL COMMENT '邀请码已经使用的次数',
    `expires_at` DATETIME(6) NULL COMMENT '邀请码失效时间；为空表示不按时间过期',
    `enabled` BIT NOT NULL COMMENT '邀请码是否启用：1 启用，0 停用',
    `created_by` BIGINT NOT NULL COMMENT '创建邀请码的用户主键 ID',
    `created_at` DATETIME(6) NULL COMMENT '邀请码创建时间，由 Hibernate 写入',
    `updated_at` DATETIME(6) NULL COMMENT '邀请码最后更新时间，由 Hibernate 写入',
    PRIMARY KEY (`id`),
    UNIQUE KEY `idx_invite_code_code` (`code`),
    KEY `idx_invite_code_enabled` (`enabled`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='注册邀请码表，保存使用次数、有效期和创建人';

CREATE TABLE `organization_tags` (
    `tag_id` VARCHAR(255) NOT NULL COMMENT '组织标签稳定标识，作为组织主键',
    `name` VARCHAR(255) NOT NULL COMMENT '组织标签展示名称',
    `description` TEXT NULL COMMENT '组织用途和范围说明',
    `parent_tag` VARCHAR(255) NULL COMMENT '父组织标签标识；顶级组织为空',
    `upload_max_size_bytes` BIGINT NULL COMMENT '非管理员单文件上传上限，单位字节；为空表示不限制',
    `created_by` BIGINT NOT NULL COMMENT '创建组织标签的用户主键 ID',
    `created_at` DATETIME(6) NULL COMMENT '组织标签创建时间，由 Hibernate 写入',
    `updated_at` DATETIME(6) NULL COMMENT '组织标签最后更新时间，由 Hibernate 写入',
    PRIMARY KEY (`tag_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='组织标签表，保存多租户组织层级和上传限制';

CREATE TABLE `recharge_orders` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '充值订单自增主键',
    `trade_no` VARCHAR(255) NOT NULL COMMENT '对外业务交易单号，全局唯一',
    `user_id` VARCHAR(64) NOT NULL COMMENT '充值用户业务标识',
    `package_id` INT NOT NULL COMMENT '所选充值套餐 ID',
    `amount` BIGINT NOT NULL COMMENT '订单金额，单位为分',
    `llm_token` BIGINT NOT NULL COMMENT '订单增加的 LLM token 数量',
    `embedding_token` BIGINT NOT NULL COMMENT '订单增加的 Embedding token 数量',
    `wx_transaction_id` VARCHAR(255) NULL COMMENT '微信支付交易流水号；未产生时为空',
    `status` ENUM('CANCELLED','FAIL','NOT_PAY','PAYING','SUCCEED') NOT NULL COMMENT '订单状态：待支付、支付中、成功、失败或已取消',
    `description` VARCHAR(255) NULL COMMENT '充值订单业务说明',
    `pay_time` DATETIME(6) NULL COMMENT '支付成功时间；未成功时为空',
    `created_at` DATETIME(6) NULL COMMENT '充值订单创建时间，由 Hibernate 写入',
    `updated_at` DATETIME(6) NULL COMMENT '充值订单最后更新时间，由 Hibernate 写入',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_recharge_orders_trade_no` (`trade_no`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='充值订单表，保存支付状态、金额和 token 权益';

CREATE TABLE `store_inbound_item` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '入库明细自增主键，仅用于系统内部关联',
    `order_id` BIGINT NULL COMMENT '所属入库单主键 ID',
    `product_sku` VARCHAR(64) NOT NULL COMMENT '入库商品 SKU，引用商品档案业务编码',
    `product_name_snapshot` VARCHAR(128) NOT NULL COMMENT '入库发生时的商品名称快照',
    `quantity` INT NOT NULL COMMENT '入库数量，确认后增加库存',
    `unit_price` DECIMAL(12,2) NULL COMMENT '入库单价，单位为元，保留两位小数',
    `total_amount` DECIMAL(12,2) NULL COMMENT '入库总金额，单位为元，保留两位小数',
    `batch_no` VARCHAR(128) NULL COMMENT '商品批次号，适用于需批次管理的商品',
    `production_date` DATE NULL COMMENT '商品生产日期；无生产日期时为空',
    `expiration_date` DATE NULL COMMENT '商品有效期；无有效期时为空',
    PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='眼镜店入库单明细表，保存每个 SKU 的数量、金额和批次快照';

CREATE TABLE `store_outbound_item` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '出库明细自增主键，仅用于系统内部关联',
    `order_id` BIGINT NULL COMMENT '所属出库单主键 ID',
    `product_sku` VARCHAR(64) NOT NULL COMMENT '出库商品 SKU，引用商品档案业务编码',
    `product_name_snapshot` VARCHAR(128) NOT NULL COMMENT '出库发生时的商品名称快照',
    `quantity` INT NOT NULL COMMENT '出库数量，确认后扣减库存',
    `unit_price` DECIMAL(12,2) NULL COMMENT '出库单价，单位为元，保留两位小数',
    `total_amount` DECIMAL(12,2) NULL COMMENT '出库总金额，单位为元，保留两位小数',
    PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='眼镜店出库单明细表，保存每个 SKU 的数量和金额快照';

CREATE TABLE `store_sales_bill_item` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '销售账单明细自增主键',
    `bill_id` BIGINT NULL COMMENT '所属销售账单主键 ID',
    `product_sku` VARCHAR(64) NOT NULL COMMENT '销售商品 SKU，引用商品档案业务编码',
    `product_name_snapshot` VARCHAR(128) NOT NULL COMMENT '销售发生时的商品名称快照',
    `quantity` INT NOT NULL COMMENT '销售数量，可用于生成销售出库',
    `unit_price` DECIMAL(12,2) NULL COMMENT '销售单价，单位为元，保留两位小数',
    `total_amount` DECIMAL(12,2) NULL COMMENT '销售明细金额，单位为元，保留两位小数',
    PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='销售账单商品明细表，保存 SKU、数量和金额快照';

ALTER TABLE `conversation_sessions`
    ADD CONSTRAINT `fk_conversation_sessions_user` FOREIGN KEY (`user_id`) REFERENCES `users` (`id`);

ALTER TABLE `conversations`
    ADD CONSTRAINT `fk_conversations_user` FOREIGN KEY (`user_id`) REFERENCES `users` (`id`);

ALTER TABLE `invite_codes`
    ADD CONSTRAINT `fk_invite_codes_created_by` FOREIGN KEY (`created_by`) REFERENCES `users` (`id`);

ALTER TABLE `organization_tags`
    ADD CONSTRAINT `fk_organization_tags_created_by` FOREIGN KEY (`created_by`) REFERENCES `users` (`id`);

ALTER TABLE `store_inbound_item`
    ADD CONSTRAINT `fk_store_inbound_item_order` FOREIGN KEY (`order_id`) REFERENCES `store_inbound_order` (`id`);

ALTER TABLE `store_outbound_item`
    ADD CONSTRAINT `fk_store_outbound_item_order` FOREIGN KEY (`order_id`) REFERENCES `store_outbound_order` (`id`);

ALTER TABLE `store_sales_bill_item`
    ADD CONSTRAINT `fk_store_sales_bill_item_bill` FOREIGN KEY (`bill_id`) REFERENCES `store_sales_bill` (`id`);
