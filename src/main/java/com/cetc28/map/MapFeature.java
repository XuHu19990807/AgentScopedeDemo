package com.cetc28.map;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 地图上的一个要素：点、线或面。
 *
 * <p>坐标统一为 WGS84，经度在前、纬度在后。point 使用 lon/lat（或 city 由
 * 本地城市库解析）；line/polygon 使用 coords。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class MapFeature {

    public static final String KIND_POINT = "point";
    public static final String KIND_LINE = "line";
    public static final String KIND_POLYGON = "polygon";
    public static final String KIND_CIRCLE = "circle";
    public static final String KIND_ELLIPSE = "ellipse";
    public static final String KIND_SECTOR = "sector";
    public static final String KIND_CYLINDER = "cylinder";
    public static final String KIND_CONE = "cone";

    private String id;

    /** point | line | polygon | circle | ellipse | sector | cylinder | cone */
    private String kind;

    private String name;
    private String label;
    private String city;
    private String province;

    private Double lon;
    private Double lat;

    /** 线/面坐标，[[lon,lat], ...] */
    private List<List<Double>> coords;

    /** 面内环，[[[lon,lat], ...], ...] */
    private List<List<List<Double>>> holes;

    /** 2d | 3d | both；为空时按前端形状配置的默认维度 */
    private String dimension;

    /** circle/sector/cylinder/cone 半径，米 */
    private Double radius;
    /** ellipse 长半轴，米 */
    private Double semiMajor;
    /** ellipse 短半轴，米 */
    private Double semiMinor;
    /** 椭圆旋转角，度，正北顺时针 */
    private Double rotation;
    /** 扇形起始角，度，正北顺时针 */
    private Double startAngle;
    /** 扇形结束角，度，正北顺时针 */
    private Double endAngle;
    /** 环形扇区内径，米 */
    private Double innerRadius;

    /** 点/平面离椭球面高度，米 */
    private Double altitude;
    /** 圆柱/圆锥高度，米 */
    private Double height;
    /** 圆柱/圆锥底面高度，米 */
    private Double baseHeight;
    /** 圆柱顶面半径，米；圆锥默认 0 */
    private Double topRadius;
    /** 圆柱/圆锥底面半径，米 */
    private Double bottomRadius;

    /** 点图标朝向，度，正北为 0、顺时针增加 */
    private Double heading;

    /**
     * 语义样式 id，例如 city、city.primary、route、route.alert、area。
     *
     * <p>后端只约定 id，不约定颜色/图标/线宽；外观由地球前端
     * {@code plot-styles.json} 解析。未知 id 由前端回落默认样式。
     */
    private String style;

    private String description;
}
