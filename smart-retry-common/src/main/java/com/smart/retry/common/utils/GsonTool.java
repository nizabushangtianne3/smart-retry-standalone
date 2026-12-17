package com.smart.retry.common.utils;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.TypeAdapter;
import com.google.gson.reflect.TypeToken;

import java.lang.reflect.Type;
import java.util.Date;
import java.util.List;

/**
 * @author gao.gwq
 * @version 1.0
 * @date 2022/4/18  13:52
 * @Description: 基于 Gson 的 JSON 序列化工具，支持泛型与日期格式定制
 */
public class GsonTool {
    private static Gson GSON = null;
    private static final Gson GSON_NULL; // 不过滤空值

    static {
        GsonBuilder gsonBuilder = new GsonBuilder();

        gsonBuilder.enableComplexMapKeySerialization() //当 Map 的 key 为复杂对象时，需要开启该方法
                //.serializeNulls() //当字段值为空或 null 时，依然对该字段进行转换
                //.excludeFieldsWithoutExposeAnnotation()//打开 Export 注解，但打开了这个注解，副作用，要转换和不转换都要加注解
                .setDateFormat("yyyy-MM-dd HH:mm:ss")//序列化日期格式  "yyyy-MM-dd"
                //.setPrettyPrinting() //自动格式化换行
                .disableHtmlEscaping(); //防止特殊字符出现乱码

        GSON = gsonBuilder.create();
        // Get the date adapter
        TypeAdapter<Date> dateTypeAdapter = GSON.getAdapter(Date.class);

        // Ensure the DateTypeAdapter is null safe
        TypeAdapter<Date> safeDateTypeAdapter = dateTypeAdapter.nullSafe();
        GSON = new GsonBuilder()
                .enableComplexMapKeySerialization()
                .setDateFormat("yyyy-MM-dd HH:mm:ss")
                .disableHtmlEscaping()
                .registerTypeAdapter(Date.class, safeDateTypeAdapter)
                .create();
        GsonBuilder gsonBuilder1 = new GsonBuilder();

        gsonBuilder1.enableComplexMapKeySerialization() //当 Map 的 key 为复杂对象时，需要开启该方法
                .serializeNulls() //当字段值为空或 null 时，依然对该字段进行转换
                //.excludeFieldsWithoutExposeAnnotation()//打开 Export 注解，但打开了这个注解，副作用，要转换和不转换都要加注解
                .setDateFormat("yyyy-MM-dd HH:mm:ss")//序列化日期格式  "yyyy-MM-dd"
                //.setPrettyPrinting() //自动格式化换行
                .disableHtmlEscaping(); //防止特殊字符出现乱码

        GSON_NULL = gsonBuilder1
                .registerTypeAdapter(Date.class, safeDateTypeAdapter)
                .create();
    }

    //获取gson解析器
    public static Gson getGson() {
        return GSON;
    }

    /**
     * 根据对象返回json  过滤空值字段
     */
    public static String toJsonStringIgnoreNull(Object object) {
        return GSON.toJson(object);
    }

    /**
     * 根据对象返回json  不过滤空值字段
     */
    public static String toJsonString(Object object) {
        return GSON_NULL.toJson(object);
    }

    /**
     * 将json转化为对应的实体对象
     * new TypeToken<List<T>>() {}.getType()
     * new TypeToken<Map<String, T>>() {}.getType()
     * new TypeToken<List<Map<String, T>>>() {}.getType()
     */
    public static <T> T fromJson(String json, Type typeOfT) {
        return GSON.fromJson(json, typeOfT);
    }

    /**
     * json 转成 特定的cls的list
     *
     * @param json
     * @param classOfT
     * @return
     */
    public static <T> List<T> fromJsonList(String json, Class<T> classOfT) {
        return GSON.fromJson(json, new TypeToken<List<T>>() {}.getType());
    }


}
