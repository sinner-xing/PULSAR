"""Link the PULSAR visual weighting step into the build copy of the pinned .82 ARM64 library."""
import hashlib
from pathlib import Path
import struct
import sys

def weighted(data,code):
    if hashlib.sha256(data).hexdigest()!='92020423ca33b2bf7aa147db64dfc0449aaac926d8273c6f7d595440fea49aee':
        raise ValueError('unexpected libVR6Dof.so')
    entry=0x605bb0
    end=entry+len(code)
    call=0x16bd14
    if not code or end>0x6067c0 or any(data[entry:end]):
        raise ValueError('invalid .82 RX layout')
    result=bytearray(data)
    # First LOAD starts at file offset and RVA zero. Keep the second LOAD unchanged.
    struct.pack_into('<QQ',result,64+32,end,end)
    result[entry:end]=code
    struct.pack_into('<I',result,call,0x94000000|((entry-call)//4))
    return bytes(result)

if __name__=='__main__':
    lib=Path(sys.argv[1])
    lib.write_bytes(weighted(lib.read_bytes(),Path(sys.argv[2]).read_bytes()))
