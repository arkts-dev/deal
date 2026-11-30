package deal.test;

import deal.codegen.AsyncExportEnvelope;
import deal.codegen.lua.LuaAbi;
import deal.codegen.lua.LuaJitAsyncExportInvoker.EnvelopeJson;
import deal.project.ProtectedPathOps;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;

/** Byte-level transport controls, independent of generated source spelling. */
public final class TransportEncodingTest {
    private static int checks;
    private static void equal(Object expected,Object actual){checks++;if(!Objects.equals(expected,actual))throw new AssertionError("expected "+expected+", got "+actual);}
    private static void rejected(String text,String reason){
        try{AsyncExportEnvelope.decodeEnvelope(text);throw new AssertionError("admitted "+text);}
        catch(EnvelopeJson.ParseException failure){equal(reason,failure.getMessage());}
    }
    private static void framedPaths(){
        for(String value:List.of("","hello","a\u0000b","😀/é")){
            var encoded=(ProtectedPathOps.ByteResult.Success)ProtectedPathOps.lengthPrefixedUtf8(value);
            equal(value,new String(encoded.bytes(),8,encoded.bytes().length-8,java.nio.charset.StandardCharsets.UTF_8));
            equal(new ProtectedPathOps.DecodedResult.Success(value),ProtectedPathOps.decodeLengthPrefixedUtf8(encoded.bytes()));
        }
        equal(new ProtectedPathOps.DecodedResult.Failure("input is null"),ProtectedPathOps.decodeLengthPrefixedUtf8(null));
        equal(new ProtectedPathOps.DecodedResult.Failure("input is shorter than the 8-byte length prefix: 7 bytes"),ProtectedPathOps.decodeLengthPrefixedUtf8(new byte[7]));
        equal(new ProtectedPathOps.DecodedResult.Failure("length prefix is negative: -1"),ProtectedPathOps.decodeLengthPrefixedUtf8(ByteBuffer.allocate(8).putLong(-1).array()));
        equal(new ProtectedPathOps.DecodedResult.Failure("length prefix 1 exceeds the available payload of 0 bytes"),ProtectedPathOps.decodeLengthPrefixedUtf8(ByteBuffer.allocate(8).putLong(1).array()));
        equal(new ProtectedPathOps.DecodedResult.Failure("payload is not strictly valid UTF-8: MalformedInputException"),ProtectedPathOps.decodeLengthPrefixedUtf8(ByteBuffer.allocate(9).putLong(1).put((byte)0xff).array()));
        equal(new ProtectedPathOps.DecodedResult.Success(""),ProtectedPathOps.decodeLengthPrefixedUtf8(ByteBuffer.allocate(9).putLong(0).put((byte)0xff).array()));
    }
    private static void luaSpelling()throws Exception{
        var values=List.of("", "safe", "a\u0000"+"9", "\u0001"+"2\u007f", "\\\"\n\r\t\u0007\b\f\u000b", "é😀");
        var script=new StringBuilder();
        for(String value:values){
            script.append("local s=").append(LuaAbi.stringLiteral(value)).append("; io.write(#s, ':'); for i=1,#s do io.write(string.format('%02x', string.byte(s,i))) end; io.write('\\n')\n");
        }
        Path root=Files.createTempDirectory("lua-spelling-");
        try{
            Files.writeString(root.resolve("probe.lua"),script);
            var result=BoundedProcess.runCaptured(List.of("luajit","probe.lua"),root);
            equal(0,result.exitCode());equal("",result.stderr());
            StringBuilder expected=new StringBuilder();
            for(String value:values){byte[] bytes=value.getBytes(java.nio.charset.StandardCharsets.UTF_8);expected.append(bytes.length).append(':').append(HexFormat.of().formatHex(bytes)).append('\n');}
            equal(expected.toString(),result.stdout());
        }finally{CompositionProductionTest.remove(root);}
        for(String key:List.of("", "0bad", "with-hyphen", "end", "é", "a\u0000"+"9")){
            equal("obj["+LuaAbi.stringLiteral(key)+"]",LuaAbi.memberAccess("obj",key));
            equal("["+LuaAbi.stringLiteral(key)+"] = value",LuaAbi.tableField(key,"value"));
        }
        for(String key:List.of("a","_a0","Upper")){equal("obj."+key,LuaAbi.memberAccess("obj",key));equal(key+" = value",LuaAbi.tableField(key,"value"));}
    }
    private static void envelopes(){
        for(String text:List.of("\\u0041", "\\uD83D\\uDE00", "\\u0000")){
            var envelope=AsyncExportEnvelope.decodeEnvelope("{\"status\":\"value\",\"descriptor\":\"string\",\"value\":\""+text+"\"}");
            String expected=switch(text){case "\\u0041"->"A";case "\\uD83D\\uDE00"->"😀";case "\\uD800"->"\uD800";default->"\u0000";};
            equal(expected,envelope.value);
        }
        rejected("{\"status\":\"value\",\"descriptor\":\"string\",\"value\":\"\\uD800\"}","unpaired high surrogate in \\u escape at offset 55");
        var error=AsyncExportEnvelope.decodeEnvelope("{\"status\":\"deal-error\",\"code\":\"E8001\",\"message\":\"outer\",\"line\":-2147483648,\"column\":2147483647,\"cause\":{\"code\":\"E8003\",\"message\":\"inner\"}}");
        equal(Integer.MIN_VALUE,error.line);equal(Integer.MAX_VALUE,error.column);equal("E8003",error.cause.code());equal("inner",error.cause.message());
        rejected("{\"status\":\"deal-error\",\"code\":\"E8001\",\"message\":\"x\",\"line\":2147483648}","malformed envelope: field 'line' is outside the signed32 range: 2147483648");
        rejected("{\"status\":\"deal-error\",\"code\":\"E8001\",\"message\":\"x\",\"line\":1.0}","malformed envelope: optional field 'line' must be a JSON integer when present, got number");
        rejected("{\"status\":\"deal-error\",\"code\":\"E8001\",\"message\":\"x\",\"cause\":null}","cause must be an error object");
    }
    private static void capturedFailures(){
        for(String out:Arrays.asList(null,"","output"))for(String err:Arrays.asList(null,"","error")){
            String expected=out==null&&err==null?null:(out==null?"":"--- stdout ---\n"+out)+(err==null?"":(out==null?"":"\n")+"--- stderr ---\n"+err);
            var cause=new IllegalStateException("child");
            var lua=new deal.codegen.lua.LuaJitAsyncExportInvocationException("failure",out,err,cause);
            var jvm=new deal.codegen.jvm.JvmAsyncExportInvocationException("failure",out,err,cause);
            equal(out,lua.stdout());equal(err,lua.stderr());equal(cause,lua.getCause());equal(expected,lua.capturedOutput());
            equal(out,jvm.stdout());equal(err,jvm.stderr());equal(cause,jvm.getCause());equal(expected,jvm.capturedOutput());
        }
    }
    public static void main(String[]args)throws Exception{framedPaths();luaSpelling();envelopes();capturedFailures();System.out.println("TransportEncodingTest: "+checks+" checks passed");}
}
