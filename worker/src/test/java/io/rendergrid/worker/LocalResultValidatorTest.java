package io.rendergrid.worker;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.io.IOException;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
class LocalResultValidatorTest {
    @TempDir Path directory;
    @Test void validatesPngAndScanlineAndMultipartExrWithoutChangingBytes() throws Exception {
        var validator = new LocalResultValidator();Path file=directory.resolve("output");
        ImageIO.write(new BufferedImage(2,2,BufferedImage.TYPE_INT_ARGB),"png",file.toFile());
        byte[] png=Files.readAllBytes(file);assertEquals("PNG",validator.validate(file,"PNG"));assertArrayEquals(png,Files.readAllBytes(file));
        assertThrows(IOException.class,()->validator.validate(file,"EXR"));
        for(boolean multipart:new boolean[]{false,true}){byte[] exr=OutputFormatFixture.exr(multipart);Files.write(file,exr);assertEquals("EXR",validator.validate(file,"EXR"));assertArrayEquals(exr,Files.readAllBytes(file));}
    }
    @Test void rejectsCorruptFileAndPreservesValidationCause() throws Exception {
        Path file=Files.write(directory.resolve("bad"),new byte[9]);
        assertNotNull(assertThrows(IOException.class,()->new LocalResultValidator().validate(file,"EXR")).getCause());
    }
}
