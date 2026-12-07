package dev.chessvision.app.vision

import android.graphics.Bitmap
import org.junit.Assert.*
import org.junit.Test

class VisionPipelineDeviceTest {
    @Test fun unsuccessfulSearchRepeatsChoicesOnceWithFreshInferenceThenVisitsAllInputs() {
        val image=Bitmap.createBitmap(400,400,Bitmap.Config.ARGB_8888)
        val fit=BoardFit(listOf(Point(20.0,20.0),Point(380.0,20.0),Point(380.0,380.0),Point(20.0,380.0)),64,.2)
        val batches=mutableListOf<List<AlternativePieceInput>>()
        var calls=mutableListOf<AlternativePieceInput>()
        val tensors=mutableListOf<FloatArray>()
        var valid=true
        val classifier=object:FrameClassifier {
            override val alternativeInputs=AlternativePieceInput.entries.toList()
            override fun classify(bitmap:Bitmap,rotationDegrees:Int,roi:Roi?)=ChessQObservation(
                FloatArray(832){if(valid) .1f else Float.NaN},FloatArray(128),FloatArray(192){Float.NaN},1.0,
                Roi(0.0,0.0,400.0,400.0),400,400,effectiveFit=if(valid)fit else null)
            override fun classifyAlternative(bitmap:Bitmap,rotationDegrees:Int,validated:ChessQObservation,input:AlternativePieceInput):ChessQObservation {
                assertSame(image,bitmap);calls+=input
                assertTrue(BoardGeometry.goodFit(validated.effectiveFit))
                val fresh=FloatArray(832){.2f};tensors+=fresh
                return validated.copy(classes=fresh,pieceInput=input.label)
            }
            override fun close()=Unit
        }
        try {
            val pipeline=VisionPipeline(classifier)
            repeat(AlternativePieceInput.entries.size * 2) { n ->
                calls=mutableListOf()
                val result=pipeline.analyze(image,0,n*1000L,acceptsObservation={false})
                assertEquals(3,result.inferenceCount);batches+=calls.toList()
            }
            for (i in batches.indices step 2) assertEquals(batches[i],batches[i+1])
            assertEquals(AlternativePieceInput.entries.toSet(),batches.flatten().toSet())
            assertEquals(AlternativePieceInput.entries.size * 4,tensors.size)
            tensors.forEachIndexed { i,a -> tensors.drop(i+1).forEach { b -> assertNotSame(a,b) } }
            pipeline.analyze(image,0,24_000,acceptsObservation={false}) // arms a repeat
            valid=false;calls.clear()
            pipeline.analyze(image,0,25_000,acceptsObservation={false});assertTrue(calls.isEmpty())
            valid=true;calls.clear()
            pipeline.analyze(image,0,26_000,acceptsObservation={false})
            assertEquals(batches[2],calls) // lost geometry cleared retry, no stale witness
        } finally { image.recycle() }
    }
    @Test fun disputeCorroborationIsFreshJournalOnlyAndStopsWhenNotRequested() {
        val fit=BoardFit(listOf(Point(20.0,20.0),Point(380.0,20.0),Point(380.0,380.0),Point(20.0,380.0)),64,.2)
        val primary=FloatArray(832){ if(it%13==0) 1f else 0f }
        var alternatives=0
        var goodGeometry=true
        var seenBitmap: Bitmap?=null
        val classifier=object: FrameClassifier {
            override fun classify(bitmap: Bitmap,rotationDegrees: Int,roi: Roi?): ChessQObservation {
                seenBitmap=bitmap
                return ChessQObservation(primary,FloatArray(128),FloatArray(192){Float.NaN},1.0,
                    Roi(0.0,0.0,400.0,400.0),400,400,effectiveFit=if(goodGeometry) fit else null,pieceInput="board-crop")
            }
            override fun classifyAlternative(bitmap: Bitmap, rotationDegrees: Int, validated: ChessQObservation): ChessQObservation {
                assertSame(seenBitmap,bitmap); alternatives++
                return validated.copy(classes=primary.copyOf().apply { this[0]=.75f },pieceInput="full-frame")
            }
            override fun close()=Unit
        }
        val image=Bitmap.createBitmap(400,400,Bitmap.Config.ARGB_8888)
        try {
            val pipeline=VisionPipeline(classifier)
            val measured=mutableListOf<ChessQObservation>()
            repeat(2) { n ->
                val result=pipeline.analyze(image,0,n*600L,onMeasured={_,o->measured+=o},
                    journalKey={if(it===primary) "original" else "different"},acceptsObservation={true})
                assertSame(primary,result.probabilities) // Even contradictory extra evidence never replaces live data.
                assertEquals("board-crop",result.observation!!.pieceInput)
            }
            assertEquals(2,alternatives); assertEquals(4,measured.size)
            assertNotSame(measured[1].classes,measured[3].classes)
            pipeline.analyze(image,0,1200,acceptsObservation={true})
            assertEquals(2,alternatives) // Dispute cleared; no extra CPU work.
            goodGeometry=false
            pipeline.analyze(image,0,2000,journalKey={"same"},acceptsObservation={true})
            assertEquals(2,alternatives) // Bad geometry cannot authorize corroboration.
            goodGeometry=true
            VisionPipeline(classifier,preferFullFrame=false).analyze(image,0,2600,
                journalKey={"same"},acceptsObservation={true})
            assertEquals(2,alternatives) // Upstream/raw mode unchanged.
        } finally { image.recycle() }
    }
    @Test fun usesValidatedGeometryAndExpiresRoiWhenObservationsAreMissing() {
        val fit = BoardFit(listOf(Point(50.0, 50.0), Point(350.0, 50.0),
            Point(350.0, 350.0), Point(50.0, 350.0)), 64, 0.3)
        var available = true
        val classifier = object : FrameClassifier {
            override fun classify(bitmap: Bitmap, rotationDegrees: Int, roi: Roi?): ChessQObservation =
                ChessQObservation(FloatArray(832) { if (available) 1f / 13 else Float.NaN },
                    FloatArray(128), FloatArray(192) { Float.NaN }, 1.0,
                    Roi(0.0, 0.0, 400.0, 400.0), 400, 400,
                    effectiveFit = if (available) fit else null,
                    geometrySource = if (available) "optical-flow" else "lost")
            override fun close() = Unit
        }
        val image = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888)
        try {
            val pipeline = VisionPipeline(classifier)
            val first = pipeline.analyze(image, 0, 0)
            assertNotNull("Valid optical fit must not be replaced by bad raw model geometry", first.probabilities)
            assertTrue(first.cropActive)
            available = false
            val missing = pipeline.analyze(image, 0, 500)
            assertNull(missing.probabilities)
            assertTrue(missing.cropActive)
            assertFalse("NaN early return must expire the stale search ROI", pipeline.analyze(image, 0, 3500).cropActive)
            available = true
            assertNotNull(pipeline.analyze(image, 0, 4000).probabilities)
        } finally { image.recycle() }
    }
    @Test fun twoPlyFlagRequiresTwoAgreeingInputsOfThisFrame() {
        val image=Bitmap.createBitmap(400,400,Bitmap.Config.ARGB_8888)
        val fit=BoardFit(listOf(Point(20.0,20.0),Point(380.0,20.0),Point(380.0,380.0),Point(20.0,380.0)),64,.2)
        var agree=false;var valid=true
        val classifier=object:FrameClassifier {
            override fun classify(bitmap:Bitmap,rotationDegrees:Int,roi:Roi?)=ChessQObservation(
                FloatArray(832){if(valid) .1f else Float.NaN},FloatArray(128),FloatArray(192){Float.NaN},1.0,
                Roi(0.0,0.0,400.0,400.0),400,400,effectiveFit=if(valid)fit else null)
            override fun classifyAlternative(bitmap:Bitmap,rotationDegrees:Int,validated:ChessQObservation)=
                validated.copy(classes=FloatArray(832){if(agree) .1f else .2f},pieceInput="full-frame")
            override fun close()=Unit
        }
        try {
            val pipeline=VisionPipeline(classifier)
            fun read(t:Long)=pipeline.analyze(image,0,t,recoveryKey={if(it[0]==.1f) "first" else "other"},acceptsObservation={true})
            val lone=read(0);assertNull(lone.probabilities);assertFalse(lone.twoPlyCorroborated)
            agree=true
            val pair=read(600);assertNotNull(pair.probabilities);assertTrue(pair.twoPlyCorroborated)
            agree=false
            val conflicting=read(1200);assertNull(conflicting.probabilities);assertFalse(conflicting.twoPlyCorroborated)
            valid=false
            val lost=read(1800);assertNull(lost.probabilities);assertFalse(lost.twoPlyCorroborated)
        } finally { image.recycle() }
    }

    @Test fun twoPlyCanUseDifferentCropsOnDifferentFreshFrames() {
        val image=Bitmap.createBitmap(400,400,Bitmap.Config.ARGB_8888)
        val fit=BoardFit(listOf(Point(20.0,20.0),Point(380.0,20.0),Point(380.0,380.0),Point(20.0,380.0)),64,.2)
        val unknown=FloatArray(832){.2f};val endpoint=FloatArray(832){.1f}
        var frame=0
        val classifier=object:FrameClassifier {
            override val alternativeInputs=listOf(AlternativePieceInput.CROP_90,AlternativePieceInput.CROP_180)
            override fun classify(bitmap:Bitmap,rotationDegrees:Int,roi:Roi?)=ChessQObservation(
                unknown,FloatArray(128),FloatArray(192),1.0,Roi(0.0,0.0,400.0,400.0),400,400,effectiveFit=fit)
            override fun classifyAlternative(bitmap:Bitmap,rotationDegrees:Int,validated:ChessQObservation,
                input:AlternativePieceInput)=validated.copy(classes=if(input==
                    (if(frame==0) AlternativePieceInput.CROP_90 else AlternativePieceInput.CROP_180)) endpoint else unknown)
            override fun close()=Unit
        }
        try {
            val pipeline=VisionPipeline(classifier)
            fun read(t:Long)=pipeline.analyze(image,0,t,recoveryKey={if(it===endpoint) "endpoint" else null},
                acceptsObservation={it===endpoint})
            val first=read(0)
            assertFalse(first.twoPlyCorroborated)
            frame=1
            val second=read(1_000)
            assertSame(endpoint,second.probabilities)
            assertTrue(second.twoPlyCorroborated)
        } finally { image.recycle() }
    }

}
