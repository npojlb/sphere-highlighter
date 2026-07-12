package cn.yanyiming.spherehighlighter;

public enum OperationMode {
    INTERSECTION("交集"),
    UNION("并集");

    private final String chineseName;

    OperationMode(String chineseName) {
        this.chineseName = chineseName;
    }

    public String chineseName() {
        return chineseName;
    }
}
