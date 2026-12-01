# 武汉市三区五类公共服务设施 WebGIS 平台

> 面向洪山区、武昌区、汉阳区的教育、医疗、文体、福利、社区五类公共服务设施一站式 WebGIS 平台，提供空间分布展示、多维检索定位、专题可视化、网络分析与统计报表能力。

![Vue 3](https://img.shields.io/badge/Vue-3.5-42B883) ![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.x-6DB33F) ![MapGIS](https://img.shields.io/badge/MapGIS-IGServer%2010.7-2196F3) ![MySQL](https://img.shields.io/badge/MySQL-8.x-4479A1) ![EPSG:4490](https://img.shields.io/badge/%E5%9D%90%E6%A0%87%E7%B3%BB-CGCS2000-blue)

---

## 功能特性

| 模块 | 功能 |
|---|---|
| **M1 地图基础** | MapGIS 瓦片底图加载、缩放/复位/上一视图、球面测距测面、全屏、地图截图 |
| **M2 查询定位** | 大类/中类/行政区/街道/关键词组合筛选、点选查询、框选查询、周边 1–5km 查询（整数米距离排序）、名称联想（300ms 防抖）、一键定位，右侧属性面板 15 字段展示 |
| **M3 专题可视化** | 五类异形符号分类图、街道/区两级分级设色（Jenks 自然断点）、点密度热力图、缩放分级聚合图，四模式动态图例；图层树三组管理、五类独立显隐与透明度；ECharts 饼图/柱状图与地图双向联动；图层叠加对比（退出恢复快照） |
| **M4 空间分析** | 客户端缓冲区（Turf，支持融合）、网络服务区（5/10/15 分钟，IGServer 路网分析）、2SFCA 可达性评价（高斯/线性/两分衰减，6 断点 5 级渲染）、分析结果统一管理与一键清除 |
| **M5 统计报表** | 分区统计表（数量/密度/每万人）、设施构成分析、达标率矩阵、Excel/CSV 导出（UTF-8 BOM、14 位时间戳文件名） |

## 系统架构

前后端分离单体 + GIS 中间件，共 3 个部署单元：

```
┌────────────────────────── 浏览器（http://localhost:80） ──────────────────────────┐
│  Vue 3 + Pinia + Leaflet + MapGIS 客户端库 + ECharts + Turf                      │
└──────────────┬───────────────────────┬───────────────────────┬──────────────────┘
               │ /                     │ /api/*                │ /igs/*
┌──────────────▼──────────┐  ┌─────────▼──────────┐  ┌─────────▼──────────┐
│  Nginx（静态站点）        │  │  Spring Boot app   │  │  MapGIS IGServer   │
│  frontend/dist          │  │  8080：8 个业务接口  │  │  6163：地图/要素/   │
│                         │  │  统一响应/错误码/日志 │  │  网络分析服务       │
└─────────────────────────┘  └─────────┬──────────┘  └────────────────────┘
                                       │
                             ┌─────────▼──────────┐
                             │  MySQL 8（3306）    │
                             │  字典/统计/分析任务  │
                             └────────────────────┘
```

- 浏览器只访问 `http://localhost`（80），经 Nginx 同源反代，禁止直连 8080/6163
- 经纬度统一 CGCS2000（EPSG:4490），字段名遵循 `SPEC/02-data-model.md §6` 映射表
- 空间数据读写只经 MapGIS（不直连 GDB），网络分析由 IGServer 功能服务承担

## 技术栈

| 层 | 技术 |
|---|---|
| 前端 | Vue 3.5 + Vite 5 + Pinia + Element Plus + Leaflet + MapGIS Client for JavaScript + ECharts 5 + @turf/turf 7 + Vitest |
| 后端 | Spring Boot 3 + JDK 21 + MyBatis + MySQL 8 + Caffeine |
| GIS | MapGIS IGServer 10.7.10.10（地图/瓦片/要素/网络分析服务）+ 天地图底图 |
| 部署 | Nginx（静态托管 + `/api`、`/igs` 反向代理） |

## 快速开始

### 环境要求

- JDK 21、Maven 3.8+
- Node.js 20+（含 npm）
- MySQL 8.x
- MapGIS IGServer 10.7.10.10（管理端 9999 / 服务端口 6163）
- Nginx

### 1. 数据库初始化

```bash
mysql -u root -p < db/schema.sql     # 建库建表（含字段 COMMENT）
mysql -u root -p < db/seed.sql       # 种子数据：25 类字典、3 区、街道、系统配置
mysql -u root -p < data/stats/stat_district_import.sql    # 分区统计预计算（702 行）
mysql -u root -p < data/stats/stat_coverage_import.sql    # 覆盖率预计算（360 行）
```

> 后两条容易漏。`STAT_DISTRICT` / `STAT_COVERAGE` 是**派生表**，`seed.sql` 只灌字典，
> 不执行这两条的话 `API-04` 返回 `2001 数据不存在`、导出只有表头。
> 数据源为 `data/clean/facility_clean.csv`，重算后覆盖导入即可（`UK_STAT` 保证不重复）。

### 2. IGServer 服务发布

在 MapGIS 管理端发布地图/要素/瓦片/网络分析服务，服务名与图层索引须与
`frontend/src/config/index.js` 的 `LAYERS` 一致，详见 [`docs/服务发布清单.md`](docs/服务发布清单.md)。

### 3. 启动后端

```bash
cd backend
mvn -q clean package
DB_USER=root DB_PASS=<你的密码> java -jar target/*.jar
# 验证：curl http://localhost:8080/api/v1/health 应返回 status=UP
```

### 4. 构建前端

```bash
cd frontend
npm ci
npm run build        # 产物输出到 frontend/dist/
```

### 5. 配置并启动 Nginx

`deploy/nginx.conf` 已包含三条路由：`/` → dist 静态站点、`/api/` → 127.0.0.1:8080、`/igs/` → 127.0.0.1:6163。

### 6. 访问

浏览器打开 <http://localhost>，启动顺序必须为：MySQL → 建库灌种子 → IGServer → 服务发布 → 后端 → Nginx → 浏览器（每步验证通过才执行下一步，见 `SPEC/06-testing.md §5`）。

## 项目结构

```
├── SPEC/                  # 项目规范（FROZEN）：需求/数据模型/接口契约/架构/约定/测试/任务
├── frontend/              # Vue 3 前端
│   ├── public/libs/       # Leaflet 与 MapGIS 客户端库（只读拷贝）
│   └── src/
│       ├── core/          # 地图内核：地图单例/服务工厂/图层注册表/事件总线/坐标工具
│       ├── api/           # axios 封装与 8 个接口的请求函数
│       ├── stores/        # Pinia：地图状态/筛选条件/UI 状态
│       ├── modules/
│       │   ├── map-base/  # M1 地图初始化与基础操作
│       │   ├── query/     # M2 属性/点选/框选/周边/联想/设施点数据层
│       │   ├── theme-viz/ # M3 分类符号/分级设色/热力/聚合/图表联动/图层对比
│       │   ├── analysis/  # M4 缓冲/服务区/可达性/结果管理
│       │   └── report/    # M5 统计报表与导出
│       ├── components/    # 图层树/动态图例/属性面板/图表容器等纯展示组件
│       └── config/        # 唯一配置源（AR-26 十二键）与五类符号定义
├── backend/               # Spring Boot 后端（controller/service/mapper/entity/dto/client/common）
├── db/                    # schema.sql / seed.sql
├── deploy/                # nginx.conf
├── scripts/               # check.sh / check.ps1 统一自检入口
├── data-scripts/          # OD 矩阵构建脚本（Python）
└── docs/                  # 过程文档：建库记录/制图说明/服务发布清单/数据说明/接口约定
```

## API 概览

统一响应包装 `{ code, msg, data, traceId }`，错误码主表见 `SPEC/05-conventions.md §4`。

| # | 方法 | 路径 | 说明 |
|---|---|---|---|
| 1 | GET | `/api/v1/meta/dict` | 类别/区/街道字典与天地图令牌 |
| 2 | GET | `/api/v1/facilities` | 设施分页查询（多条件 AND 组合） |
| 3 | GET | `/api/v1/facilities/suggest` | 名称补全（代理高德，Caffeine 缓存） |
| 4 | GET | `/api/v1/statistics/district` | 分区统计（count/density/perCapita） |
| 5 | POST | `/api/v1/analysis/service-area` | 网络服务区（24h 幂等缓存） |
| 6 | POST | `/api/v1/analysis/accessibility` | 2SFCA 可达性（阈值仅 5/10/15） |
| 7 | POST | `/api/v1/export/excel` | Excel/CSV 导出（文件流） |
| 8 | GET | `/api/v1/health` | 组件级健康检查（MySQL/IGServer/OD 矩阵） |

## 自检与测试

```bash
# 前端：ESLint + 构建 + 依赖规则 + 单元测试（100+ 断言）
bash scripts/check.sh CHK-LINT CHK-BUILD CHK-DEP CHK-UNIT

# 后端
cd backend && mvn -q test

# 全量
bash scripts/check.sh all
```

输出格式固定为 `CHECK <ID> PASS|FAIL <摘要>`，退出码 0=全过、1=有失败、2=环境异常。

## 文档

- `SPEC/` —— 项目唯一规范源（FROZEN）：`00-overview` 总览与术语、`01-requirements` 功能需求与验收标准、`02-data-model` 字段映射唯一权威、`03-api-contract` 接口契约、`04-architecture` 架构与目录边界、`05-conventions` 编码规范与禁令、`06-testing` 测试契约、`07-tasks` 任务拆分
- `docs/` —— 过程文档：[建库记录](docs/建库记录.md)、[制图说明](docs/制图说明.md)、[服务发布清单](docs/服务发布清单.md)、[数据说明](docs/数据说明.md)、[接口约定](docs/接口约定.md)

## 数据来源

- POI 数据：高德开放平台 Web 服务（GCJ-02 采集，已统一转 WGS84/CGCS2000，抽样偏差 < 50m）
- 底图：天地图（合规底图）或 MapGIS 自制瓦片
- 路网：OSM 数据导入 MapGIS 后建拓扑与网络数据集
- 行政区划与常住人口：公开统计资料

## 团队

七人小组按模块边界分工：R1 数据采集与清洗 · R2 GDB 建库与制图 · R3 前端架构与地图内核 · R4 前端交互与专题可视化 · R5 前端分析与联调 · R6 后端架构与 IGServer · R7 后端业务 API 与契约。
