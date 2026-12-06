package io.rendergrid.validation;

import java.io.IOException;

/** parser가 사용하는 읽기·탐색 연산만 제공한다. 입력 자원의 종료 권한은 갖지 않는다. */
interface ReadOnlyCursor {
    long length() throws IOException;
    long getFilePointer() throws IOException;
    void seek(long position) throws IOException;
    void readFully(byte[] bytes) throws IOException;
    void readFully(byte[] bytes, int offset, int count) throws IOException;
    int readUnsignedByte() throws IOException;
    int readInt() throws IOException;
    long readLong() throws IOException;
}
