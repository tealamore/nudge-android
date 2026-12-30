import java.awt.*; import java.awt.image.*; import java.io.*; import java.util.*; import javax.imageio.*; import javax.imageio.stream.*;
public class Shots { public static void main(String[] a) throws Exception {
  File[] fs = new File(a[0]).listFiles((d,n)->n.endsWith(".png")); Arrays.sort(fs);
  for (File f : fs) { BufferedImage p = ImageIO.read(f); int w=400, h=p.getHeight()*w/p.getWidth();
    BufferedImage o = new BufferedImage(w,h,BufferedImage.TYPE_INT_RGB); Graphics2D g=o.createGraphics(); g.setColor(Color.WHITE); g.fillRect(0,0,w,h);
    g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,RenderingHints.VALUE_INTERPOLATION_BICUBIC); g.drawImage(p.getScaledInstance(w,h,Image.SCALE_AREA_AVERAGING),0,0,null);
    ByteArrayOutputStream b=new ByteArrayOutputStream(); ImageWriter wr=ImageIO.getImageWritersByFormatName("jpg").next(); ImageWriteParam q=wr.getDefaultWriteParam(); q.setCompressionMode(ImageWriteParam.MODE_EXPLICIT); q.setCompressionQuality(0.6f);
    wr.setOutput(new MemoryCacheImageOutputStream(b)); wr.write(null,new IIOImage(o,null,null),q); wr.dispose();
    System.out.println("SHOT "+f.getName().replace(".png","")+" "+Base64.getEncoder().encodeToString(b.toByteArray())); } } }
